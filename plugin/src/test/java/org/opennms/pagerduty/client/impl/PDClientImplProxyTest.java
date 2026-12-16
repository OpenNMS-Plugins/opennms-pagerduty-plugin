/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2026-2026 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2026 The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is a registered trademark of The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * OpenNMS(R) is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with OpenNMS(R).  If not, see:
 *      http://www.gnu.org/licenses/
 *
 * For more information contact:
 *     OpenNMS(R) Licensing <license@opennms.org>
 *     http://www.opennms.org/
 *     http://www.opennms.com/
 *******************************************************************************/

package org.opennms.pagerduty.client.impl;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.opennms.integration.api.v1.config.events.AlarmType;
import org.opennms.integration.api.v1.events.EventForwarder;
import org.opennms.integration.api.v1.model.InMemoryEvent;
import org.opennms.integration.api.v1.model.Severity;
import org.opennms.integration.api.v1.model.immutables.ImmutableAlarm;
import org.opennms.integrations.pagerduty.PagerDutyForwarder;
import org.opennms.integrations.pagerduty.PagerDutyPluginConfig;
import org.opennms.integrations.pagerduty.PagerDutyServiceConfig;
import org.opennms.pagerduty.client.api.PDEvent;

import com.sun.net.httpserver.HttpServer;

import okhttp3.Credentials;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Sends events to a local proxy that records each CONNECT request. The proxy never opens the
 * tunnel, so no test reaches PagerDuty.
 */
public class PDClientImplProxyTest {

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private ServerSocket proxy;

    @Before
    public void startProxy() throws IOException {
        proxy = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread thread = new Thread(this::serve, "test-proxy");
        thread.setDaemon(true);
        thread.start();
    }

    @After
    public void stopProxy() throws IOException {
        proxy.close();
    }

    @Test
    public void sendsTheEventThroughTheProxy() {
        Exception e = send("http://127.0.0.1:" + proxy.getLocalPort());

        assertThat(requests, hasSize(1));
        assertThat(requests.get(0), containsString("CONNECT events.pagerduty.com:443"));
        // No credentials are set, so the call stops at the 407 of the proxy
        assertThat(e.getMessage(), containsString("authenticate with proxy"));
    }

    @Test
    public void logsInToTheProxyOnce() {
        Exception e = send("http://svc%40corp:secret@127.0.0.1:" + proxy.getLocalPort());

        assertThat(requests, hasSize(2));
        assertThat(requests.get(0), not(containsString("Proxy-Authorization")));
        assertThat(requests.get(1), containsString("Proxy-Authorization: " + Credentials.basic("svc@corp", "secret")));
        // The proxy accepts the login and then refuses the tunnel
        assertThat(e.getMessage(), containsString("503"));
    }

    @Test
    public void invalidProxySettingCausesASendEventFailedEvent() {
        EventForwarder eventForwarder = mock(EventForwarder.class);
        ProxyResolver resolver = resolver("https://proxy.example.com");
        PagerDutyForwarder forwarder = new PagerDutyForwarder(eventForwarder, () -> new PDClientImpl(resolver),
                new PagerDutyPluginConfig("OpenNMS", "http://127.0.0.1:8980/opennms/alarm/detail.htm?id=%d"),
                new PagerDutyServiceConfig("pid", "key", "true", Duration.ZERO));
        try {
            forwarder.handleNewOrUpdatedAlarm(ImmutableAlarm.newBuilder()
                    .setId(1)
                    .setReductionKey("uei.opennms.org/nodes/nodeDown::1")
                    .setSeverity(Severity.MAJOR)
                    .setType(AlarmType.PROBLEM)
                    .setLogMessage("Node down")
                    .build());

            ArgumentCaptor<InMemoryEvent> event = ArgumentCaptor.forClass(InMemoryEvent.class);
            verify(eventForwarder, timeout(5000)).sendAsync(event.capture());
            assertThat(event.getValue().getUei(), equalTo("uei.opennms.org/pagerduty/sendEventFailed"));
            assertThat(event.getValue().getParameterValue("message").orElse(""), containsString("HTTPS_PROXY"));
        } finally {
            forwarder.close();
        }
    }

    /** The redirect goes to a URL that needs an invalid proxy setting, after the guard has seen the request. */
    @Test
    public void doesNotFollowRedirects() throws Exception {
        for (String location : new String[] {"https://pagerduty.invalid/", "/other"}) {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/", exchange -> {
                exchange.getResponseHeaders().add("Location", location);
                exchange.sendResponseHeaders(exchange.getRequestMethod().equals("POST") ? 302 : 200, -1);
                exchange.close();
            });
            server.start();
            try {
                Request request = new Request.Builder()
                        .url("http://127.0.0.1:" + server.getAddress().getPort() + "/")
                        .post(RequestBody.create(null, "event"))
                        .build();
                try (Response response = PDClientImpl.httpClient(resolver("https://proxy.example.com")).newCall(request).execute()) {
                    assertThat(response.code(), equalTo(302));
                }
            } finally {
                server.stop(0);
            }
        }
    }

    private static Exception send(String proxyUrl) {
        PDClientImpl client = new PDClientImpl(resolver(proxyUrl));
        return assertThrows(ExecutionException.class, () -> client.sendEvent(new PDEvent()).get(10, TimeUnit.SECONDS));
    }

    private static ProxyResolver resolver(String proxyUrl) {
        Map<String, String> env = Collections.singletonMap("HTTPS_PROXY", proxyUrl);
        return new ProxyResolver(new Properties(), env);
    }

    /** Answers 407 to a request without credentials, and 503 to a request with credentials. */
    private void serve() {
        while (!proxy.isClosed()) {
            try (Socket socket = proxy.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                StringBuilder request = new StringBuilder();
                for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                    request.append(line).append('\n');
                }
                requests.add(request.toString());
                String status = request.indexOf("Proxy-Authorization") < 0
                        ? "407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\""
                        : "503 Service Unavailable";
                socket.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException e) {
                // The test closed the socket
            }
        }
    }
}
