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

import okhttp3.Address;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.Route;
import org.junit.Test;

import java.io.IOException;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ProxyResolverTest {

    private static final URI PAGERDUTY = URI.create("https://events.pagerduty.com/v2/enqueue");

    @Test
    public void noConfigurationUsesTheDefaultSelector() {
        RecordingSelector jvmDefault = new RecordingSelector();
        ProxyResolver resolver = new ProxyResolver(new Properties(), Collections.emptyMap(), () -> jvmDefault);

        assertEquals(jvmDefault.proxies, resolver.select(PAGERDUTY));
        assertEquals("not set, the JVM default applies", resolver.describe());
        assertNull(resolver.proxyAuthorizationFor("https", jvmDefault.proxies.get(0)));

        resolver.connectFailed(PAGERDUTY, jvmDefault.proxies.get(0).address(), new IOException("refused"));
        assertEquals(PAGERDUTY, jvmDefault.failed);
    }

    @Test
    public void settingsAndBypassListWinOverTheDefaultSelector() {
        RecordingSelector jvmDefault = new RecordingSelector();
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://proxy.example.com:3128"), () -> jvmDefault);
        assertProxy(resolver.select(PAGERDUTY), "proxy.example.com", 3128);

        resolver = new ProxyResolver(new Properties(), env("NO_PROXY", ".pagerduty.com"), () -> jvmDefault);
        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(PAGERDUTY));
    }

    @Test
    public void noDefaultSelectorMeansDirect() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), Collections.emptyMap(), () -> null);

        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(PAGERDUTY));
    }

    @Test
    public void invalidSettingWithLowerPriorityIsIgnored() {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", "jvm-proxy.example.com");
        properties.setProperty("http.proxyHost", "jvm-proxy.example.com");
        properties.setProperty("http.proxyPort", "none");
        ProxyResolver resolver = new ProxyResolver(properties,
                env("HTTPS_PROXY", "https://proxy.example.com:3128", "HTTP_PROXY", "http://"));

        assertNull(resolver.configurationError("https"));
        assertProxy(resolver.select(PAGERDUTY), "jvm-proxy.example.com", 443);
        // The setting for http URLs is invalid, and only these are affected
        assertTrue(resolver.configurationError("http").contains("http.proxyPort"));
    }

    @Test
    public void invalidSettingDoesNotFallBackToALowerPriority() {
        ProxyResolver resolver = new ProxyResolver(new Properties(),
                env("HTTPS_PROXY", "https://proxy.example.com", "HTTP_PROXY", "http://proxy.example.com:3128"));

        assertTrue(resolver.configurationError("https").contains("HTTPS_PROXY"));
        assertNull(resolver.configurationError("http"));
    }

    @Test
    public void jvmProxyHostMustBeAHostAndIsNotPrinted() {
        for (String host : new String[] {"http://svc:secret@proxy.example.com", "svc:secret@proxy.example.com",
                "svc:secret", "proxy.example.com:3128", "proxy.example.com/secret"}) {
            ProxyResolver resolver = new ProxyResolver(jvmHost(host), Collections.emptyMap());

            assertEquals("https.proxyHost is not a host name or an IP address", resolver.configurationError("https"));
            assertFalse(resolver.describe(), resolver.describe().contains("secret"));
        }
        for (String host : new String[] {"proxy.example.com", "my_proxy", "192.0.2.1", "fd00::10", "[fd00::10]", "fe80::1%eth0"}) {
            assertNull(host, new ProxyResolver(jvmHost(host), Collections.emptyMap()).configurationError("https"));
        }
    }

    @Test
    public void underscoreInTheProxyUrlHostIsAccepted() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://svc%40corp:p%3Ass@squid_proxy:3128"));
        assertNull(resolver.configurationError("https"));
        assertProxy(resolver.select(PAGERDUTY), "squid_proxy", 3128);
        assertEquals(okhttp3.Credentials.basic("svc@corp", "p:ss"),
                resolver.proxyAuthorizationFor("https", resolver.select(PAGERDUTY).get(0)));

        assertProxy(new ProxyResolver(new Properties(), env("HTTPS_PROXY", "squid_proxy")).select(PAGERDUTY), "squid_proxy", 80);

        for (String value : new String[] {"http://squid_proxy:0", "http://squid_proxy:65536", "http://squid_proxy:port",
                "http://svc:secret@squid_proxy:port"}) {
            String error = new ProxyResolver(new Properties(), env("HTTPS_PROXY", value)).configurationError("https");
            assertTrue(value, error != null && error.startsWith("HTTPS_PROXY") && !error.contains("secret"));
        }
    }

    @Test
    public void credentialsAreSentOnlyWhenTheProxyOffersBasic() throws Exception {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://svc:secret@proxy.example.com:3128"));

        for (String[] offered : new String[][] {{"Basic realm=\"proxy\""}, {"basic"}, {"Negotiate", "Basic realm=\"proxy\""},
                {"Negotiate, Basic realm=\"proxy\""}}) {
            Request request = authenticate(resolver, offered);
            assertEquals(String.join(" + ", offered), okhttp3.Credentials.basic("svc", "secret"), request.header("Proxy-Authorization"));
        }
        for (String[] offered : new String[][] {{"NTLM"}, {"Negotiate", "NTLM"}, {"Digest realm=\"Basic access\""}, {}}) {
            assertNull(String.join(" + ", offered), authenticate(resolver, offered));
        }
    }

    private static Request authenticate(ProxyResolver resolver, String... offered) throws IOException {
        OkHttpClient client = new OkHttpClient();
        Address address = new Address("events.pagerduty.com", 443, client.dns(), client.socketFactory(), client.sslSocketFactory(),
                client.hostnameVerifier(), client.certificatePinner(), client.proxyAuthenticator(), null, client.protocols(),
                client.connectionSpecs(), resolver);
        Route route = new Route(address, resolver.select(PAGERDUTY).get(0), InetSocketAddress.createUnresolved("proxy.example.com", 3128));
        Response.Builder response = new Response.Builder()
                .request(new Request.Builder().url(PAGERDUTY.toString()).build())
                .protocol(Protocol.HTTP_1_1)
                .code(407)
                .message("Proxy Authentication Required");
        for (String challenge : offered) {
            response.addHeader("Proxy-Authenticate", challenge);
        }
        return resolver.proxyAuthenticator().authenticate(route, response.build());
    }

    @Test
    public void proxyUrlPortOutOfRangeIsAnError() {
        for (String port : new String[] {"0", "65536"}) {
            ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://proxy.example.com:" + port));

            assertEquals("HTTPS_PROXY port " + port + " is not a valid port", resolver.configurationError("https"));
        }
    }

    @Test
    public void httpsProxyVariableIsUsedForHttpsUrls() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://proxy.example.com:3128"));

        assertProxy(resolver.select(PAGERDUTY), "proxy.example.com", 3128);
        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(URI.create("http://plain.example.com/")));
    }

    @Test
    public void lowerCaseVariablesAndBareHostPortAreAccepted() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("https_proxy", "proxy.example.com:8080"));

        assertProxy(resolver.select(PAGERDUTY), "proxy.example.com", 8080);
    }

    @Test
    public void httpProxyVariableIsNotUsedForHttpsUrls() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTP_PROXY", "http://proxy.example.com:3128"), () -> null);

        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(PAGERDUTY));
        assertTrue(resolver.describe(), resolver.describe().startsWith("https not set, the JVM default applies, http via "));
        assertProxy(resolver.select(URI.create("http://plain.example.com/")), "proxy.example.com", 3128);
    }

    @Test
    public void jvmPropertiesWinOverTheEnvironment() {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", "jvm-proxy.example.com");
        properties.setProperty("https.proxyPort", "3129");
        ProxyResolver resolver = new ProxyResolver(properties, env("HTTPS_PROXY", "http://env-proxy.example.com:3128"));

        assertProxy(resolver.select(PAGERDUTY), "jvm-proxy.example.com", 3129);
    }

    @Test
    public void jvmHttpsProxyPortDefaultsLikeTheJdk() {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", "jvm-proxy.example.com");

        assertProxy(new ProxyResolver(properties, Collections.emptyMap()).select(PAGERDUTY), "jvm-proxy.example.com", 443);
    }

    @Test
    public void noProxyListBypassesTheProxy() {
        Map<String, String> env = env("HTTPS_PROXY", "http://proxy.example.com:3128");
        env.put("NO_PROXY", ".pagerduty.com, internal.example.com:8443");
        ProxyResolver resolver = new ProxyResolver(new Properties(), env);

        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(PAGERDUTY));
        assertTrue(resolver.bypasses("internal.example.com"));
        assertTrue(resolver.bypasses("api.internal.example.com"));
        assertFalse(resolver.bypasses("other.example.com"));
        assertTrue(resolver.bypasses("localhost"));
        assertTrue(resolver.bypasses("127.0.0.1"));
    }

    @Test
    public void jvmNonProxyHostsWildcardsBypassTheProxy() {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", "proxy.example.com");
        properties.setProperty("http.nonProxyHosts", "*.pagerduty.com|build.example.com|example.org|.example.net");
        ProxyResolver resolver = new ProxyResolver(properties, Collections.emptyMap());

        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(PAGERDUTY));
        assertTrue(resolver.bypasses("build.example.com"));
        assertFalse(resolver.bypasses("www.example.com"));
        // A JDK entry without a wildcard is an exact name, unlike NO_PROXY
        assertTrue(resolver.bypasses("example.org"));
        assertFalse(resolver.bypasses("www.example.org"));
        // A leading dot is not a wildcard for the JDK, so the entry matches no host
        assertFalse(resolver.bypasses("www.example.net"));
        assertFalse(resolver.bypasses("example.net"));
    }

    @Test
    public void ipv6LiteralInNoProxyMatchesTheBracketedHost() {
        ProxyResolver resolver = new ProxyResolver(new Properties(),
                env("HTTPS_PROXY", "http://proxy.example.com:3128", "NO_PROXY", "fd00::10, [fd00::20]:8443"));

        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(URI.create("https://[fd00::10]/api")));
        assertTrue(resolver.bypasses("[fd00::20]"));
        assertTrue(resolver.bypasses("[::1]"));
        assertFalse(resolver.bypasses("[fd00::30]"));
    }

    @Test
    public void credentialsFollowTheSelectedProxy() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env(
                "HTTPS_PROXY", "http://secure:one@proxy.example.com:3128",
                "HTTP_PROXY", "http://plain:two@proxy.example.com:3128"));

        Proxy proxy = resolver.select(PAGERDUTY).get(0);
        assertEquals(okhttp3.Credentials.basic("secure", "one"), resolver.proxyAuthorizationFor("https", proxy));
        assertEquals(okhttp3.Credentials.basic("plain", "two"), resolver.proxyAuthorizationFor("http", proxy));

        // The https proxy has no user, so no credentials are borrowed from the http proxy
        resolver = new ProxyResolver(new Properties(), env(
                "HTTPS_PROXY", "http://proxy.example.com:3128",
                "HTTP_PROXY", "http://plain:two@proxy.example.com:3128"));
        assertNull(resolver.proxyAuthorizationFor("https", resolver.select(PAGERDUTY).get(0)));
    }

    @Test
    public void jvmProxyPortOutOfRangeIsAnError() {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", "proxy.example.com");
        properties.setProperty("https.proxyPort", "65536");

        ProxyResolver resolver = new ProxyResolver(properties, Collections.emptyMap());

        assertTrue(resolver.configurationError("https"), resolver.configurationError("https").contains("https.proxyPort"));
        assertTrue(resolver.describe(), resolver.describe().startsWith("https via invalid setting"));
    }

    @Test
    public void httpsProxyUrlIsAnError() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "https://proxy.example.com"));

        assertTrue(resolver.configurationError("https"), resolver.configurationError("https").contains("HTTPS_PROXY uses https://"));
    }

    @Test
    public void validSettingsHaveNoError() {
        assertNull(new ProxyResolver(new Properties(), Collections.emptyMap()).configurationError("https"));
        assertNull(new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://proxy.example.com:3128")).configurationError("https"));
    }

    @Test
    public void invalidSettingStopsEveryRequest() throws Exception {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "https://proxy.example.com"));
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(resolver.configurationGuard()).build();

        try {
            client.newCall(new Request.Builder().url("https://pagerduty.invalid/").build()).execute();
            fail("expected the request to fail before the connection");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith("Proxy setting invalid: HTTPS_PROXY uses https://"));
        }
    }

    @Test
    public void plusInTheProxyPasswordIsLiteral() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://svc:a+b%2Bc@proxy.example.com:3128"));

        assertEquals(okhttp3.Credentials.basic("svc", "a+b+c"), resolver.proxyAuthorizationFor("https", resolver.select(PAGERDUTY).get(0)));
    }

    @Test
    public void starBypassesEverything() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://proxy.example.com:3128", "NO_PROXY", "*"));

        assertEquals(Collections.singletonList(Proxy.NO_PROXY), resolver.select(PAGERDUTY));
    }

    @Test
    public void credentialsInTheProxyUrlGiveAProxyAuthorizationHeader() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://svc%40corp:p%3Ass@proxy.example.com:3128"));

        Proxy proxy = resolver.select(PAGERDUTY).get(0);
        assertEquals(okhttp3.Credentials.basic("svc@corp", "p:ss"), resolver.proxyAuthorizationFor("https", proxy));
        assertNull(resolver.proxyAuthorizationFor("https", new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("other.example.com", 3128))));
        assertFalse("the password must not be logged", resolver.describe().contains("p:ss"));
        assertTrue(resolver.describe().contains("svc@corp"));
    }

    @Test
    public void jvmProxyUserAndPasswordAreUsed() {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", "proxy.example.com");
        properties.setProperty("https.proxyPort", "3128");
        properties.setProperty("https.proxyUser", "svc");
        properties.setProperty("https.proxyPassword", "secret");
        ProxyResolver resolver = new ProxyResolver(properties, Collections.emptyMap());

        Proxy proxy = resolver.select(PAGERDUTY).get(0);
        assertEquals(okhttp3.Credentials.basic("svc", "secret"), resolver.proxyAuthorizationFor("https", proxy));
    }

    @Test
    public void proxyWithoutCredentialsGivesNoHeader() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://proxy.example.com:3128"));

        assertNull(resolver.proxyAuthorizationFor("https", resolver.select(PAGERDUTY).get(0)));
    }

    @Test
    public void invalidProxyValueIsAnError() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "http://"));

        assertTrue(resolver.configurationError("https"), resolver.configurationError("https").contains("HTTPS_PROXY"));
    }

    @Test
    public void invalidSettingDoesNotStopAHostThatBypassesTheProxy() {
        ProxyResolver resolver = new ProxyResolver(new Properties(), env("HTTPS_PROXY", "https://proxy.example.com"));
        OkHttpClient client = new OkHttpClient.Builder().proxySelector(resolver).addInterceptor(resolver.configurationGuard()).build();

        try {
            client.newCall(new Request.Builder().url("https://127.0.0.1:1/").build()).execute();
            fail("expected the connection to fail");
        } catch (IOException e) {
            assertFalse(e.getMessage(), e.getMessage().contains("Proxy setting invalid"));
        }
    }

    /** Stands in for the default proxy selector of the JVM. */
    private static class RecordingSelector extends ProxySelector {
        final List<Proxy> proxies = Collections.singletonList(
                new Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("socks.example.com", 1080)));
        URI failed;

        @Override
        public List<Proxy> select(URI uri) {
            return proxies;
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException e) {
            failed = uri;
        }
    }

    private static Properties jvmHost(String host) {
        Properties properties = new Properties();
        properties.setProperty("https.proxyHost", host);
        return properties;
    }

    private static void assertProxy(List<Proxy> proxies, String host, int port) {
        assertEquals(1, proxies.size());
        Proxy proxy = proxies.get(0);
        assertEquals(Proxy.Type.HTTP, proxy.type());
        InetSocketAddress address = (InetSocketAddress) proxy.address();
        assertEquals(host, address.getHostString());
        assertEquals(port, address.getPort());
    }

    private static Map<String, String> env(String... keyValues) {
        Map<String, String> env = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            env.put(keyValues[i], keyValues[i + 1]);
        }
        return env;
    }
}
