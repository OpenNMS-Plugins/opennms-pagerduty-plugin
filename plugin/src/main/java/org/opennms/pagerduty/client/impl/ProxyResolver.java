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

import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Resolves the HTTP proxy for outgoing calls from the JVM and the process environment, the
 * way curl and most tools do, so no proxy settings are needed in the plugin.
 *
 * <p>Precedence for an https URL: {@code https.proxyHost} JVM property, then {@code HTTPS_PROXY},
 * then {@code HTTP_PROXY}. For an http URL: {@code http.proxyHost}, then {@code HTTP_PROXY}.
 * Upper and lower case variable names are both accepted. A proxy variable holds a URL such as
 * {@code http://user:pass@proxy.example.com:3128}; user and password are URL-decoded. Only a
 * plain HTTP proxy is supported: OkHttp does not speak TLS to a proxy. An {@code https://} proxy
 * URL or an invalid proxy value stops every call with an error, see {@link #configurationGuard()}.
 * Hosts listed in {@code NO_PROXY} (comma separated, a name or a leading dot also matches
 * subdomains) or {@code http.nonProxyHosts} (pipe separated, exact names or {@code *} wildcards,
 * like the JDK) connect directly, as do localhost addresses.
 */
public final class ProxyResolver extends ProxySelector {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyResolver.class);
    private static final List<Proxy> DIRECT = Collections.singletonList(Proxy.NO_PROXY);

    /** A proxy with the credentials that apply to it. */
    static final class ProxyEntry {
        final Proxy proxy;
        final String host;
        final int port;
        final String user;
        final String password;
        final String source;

        ProxyEntry(String host, int port, String user, String password, String source) {
            this.host = host;
            this.port = port;
            this.user = user;
            this.password = password;
            this.source = source;
            this.proxy = new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port));
        }

        boolean matches(Proxy candidate) {
            if (candidate == null || !(candidate.address() instanceof InetSocketAddress)) {
                return false;
            }
            InetSocketAddress address = (InetSocketAddress) candidate.address();
            return host.equalsIgnoreCase(address.getHostString()) && port == address.getPort();
        }

        @Override
        public String toString() {
            return host + ":" + port + (user != null ? " (user " + user + ")" : "") + " from " + source;
        }
    }

    /** A host that connects directly. NO_PROXY names also match subdomains, JDK names do not. */
    static final class NoProxyEntry {
        final String value;
        final boolean matchesSubdomains;

        NoProxyEntry(String value, boolean matchesSubdomains) {
            this.value = value;
            this.matchesSubdomains = matchesSubdomains;
        }

        @Override
        public String toString() {
            return value;
        }
    }

    private final ProxyEntry httpsProxy;
    private final ProxyEntry httpProxy;
    private final List<NoProxyEntry> noProxy;
    /** Why the proxy settings cannot be used, or null when they are valid. */
    private final String configurationError;

    /** Resolves from the system properties and the environment of this JVM. */
    public static ProxyResolver fromEnvironment() {
        return new ProxyResolver(System.getProperties(), System.getenv());
    }

    ProxyResolver(Properties properties, Map<String, String> env) {
        List<String> errors = new ArrayList<>();
        ProxyEntry httpsFromJvm = fromJvm(properties, "https", 443, errors);
        ProxyEntry httpFromJvm = fromJvm(properties, "http", 80, errors);
        ProxyEntry httpsFromEnv = fromEnv(env, "HTTPS_PROXY", errors);
        ProxyEntry httpFromEnv = fromEnv(env, "HTTP_PROXY", errors);

        this.httpsProxy = first(httpsFromJvm, httpsFromEnv, httpFromEnv);
        this.httpProxy = first(httpFromJvm, httpFromEnv);
        this.noProxy = noProxyList(properties, env);
        this.configurationError = errors.isEmpty() ? null : String.join("; ", errors);
        if (configurationError != null) {
            LOG.error("Proxy setting invalid: {}", configurationError);
        }
    }

    /** Why the proxy settings cannot be used, or null when they are valid. */
    public String configurationError() {
        return configurationError;
    }

    /**
     * Stops every request with an error while the proxy settings are invalid. A wrong value
     * must not lead to a direct connection that the network may not allow.
     */
    public Interceptor configurationGuard() {
        return chain -> {
            if (configurationError != null) {
                throw new IOException("Proxy setting invalid: " + configurationError + ". Fix the value and restart OpenNMS.");
            }
            return chain.proceed(chain.request());
        };
    }

    private static ProxyEntry first(ProxyEntry... candidates) {
        for (ProxyEntry candidate : candidates) {
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static ProxyEntry fromJvm(Properties properties, String scheme, int defaultPort, List<String> errors) {
        String host = trimToNull(properties.getProperty(scheme + ".proxyHost"));
        if (host == null) {
            return null;
        }
        int port = defaultPort;
        String portValue = trimToNull(properties.getProperty(scheme + ".proxyPort"));
        if (portValue != null) {
            try {
                port = Integer.parseInt(portValue);
                if (port < 1 || port > 65535) {
                    throw new NumberFormatException("out of range");
                }
            } catch (NumberFormatException e) {
                errors.add(scheme + ".proxyPort '" + portValue + "' is not a valid port");
                return null;
            }
        }
        return new ProxyEntry(host, port,
                trimToNull(properties.getProperty(scheme + ".proxyUser")),
                properties.getProperty(scheme + ".proxyPassword"),
                scheme + ".proxyHost");
    }

    private static ProxyEntry fromEnv(Map<String, String> env, String name, List<String> errors) {
        String value = trimToNull(env.get(name));
        String source = name;
        if (value == null) {
            value = trimToNull(env.get(name.toLowerCase(Locale.ROOT)));
            source = name.toLowerCase(Locale.ROOT);
        }
        if (value == null) {
            return null;
        }
        try {
            // A bare host:port is common; give it a scheme so URI can parse it
            URI uri = URI.create(value.contains("://") ? value : "http://" + value);
            // The value is never printed, since it can carry the proxy password
            if (uri.getHost() == null) {
                errors.add(source + " has no host");
                return null;
            }
            if (!"http".equalsIgnoreCase(uri.getScheme())) {
                errors.add(source + " uses " + uri.getScheme() + "://, only an http:// proxy URL is supported");
                return null;
            }
            int port = uri.getPort() != -1 ? uri.getPort() : 80;
            String user = null;
            String password = null;
            if (uri.getRawUserInfo() != null) {
                String[] parts = uri.getRawUserInfo().split(":", 2);
                user = decode(parts[0]);
                password = parts.length > 1 ? decode(parts[1]) : "";
            }
            return new ProxyEntry(uri.getHost(), port, user, password, source);
        } catch (IllegalArgumentException e) {
            errors.add(source + " is not a valid proxy URL");
            return null;
        }
    }

    private static List<NoProxyEntry> noProxyList(Properties properties, Map<String, String> env) {
        List<NoProxyEntry> entries = new ArrayList<>();
        for (String local : Arrays.asList("localhost", "127.*", "::1")) {
            entries.add(new NoProxyEntry(local, false));
        }
        String jvm = trimToNull(properties.getProperty("http.nonProxyHosts"));
        if (jvm != null) {
            for (String entry : jvm.split("\\|")) {
                addNoProxy(entries, entry, false);
            }
        }
        String envValue = trimToNull(env.get("NO_PROXY"));
        if (envValue == null) {
            envValue = trimToNull(env.get("no_proxy"));
        }
        if (envValue != null) {
            for (String entry : envValue.split(",")) {
                addNoProxy(entries, entry, true);
            }
        }
        return entries;
    }

    private static void addNoProxy(List<NoProxyEntry> entries, String entry, boolean matchesSubdomains) {
        String value = trimToNull(entry);
        if (value == null) {
            return;
        }
        // A bracketed IPv6 literal such as [fd00::10]:8080 is stored without brackets and port
        if (value.startsWith("[") && value.contains("]")) {
            value = value.substring(1, value.indexOf(']'));
        }
        // Drop a port suffix such as example.com:8080; a bare IPv6 literal has more than one colon
        int colon = value.lastIndexOf(':');
        if (colon > 0 && value.indexOf(':') == colon) {
            value = value.substring(0, colon);
        }
        entries.add(new NoProxyEntry(value.toLowerCase(Locale.ROOT), matchesSubdomains));
    }

    @Override
    public List<Proxy> select(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return DIRECT;
        }
        ProxyEntry entry = "https".equalsIgnoreCase(uri.getScheme()) ? httpsProxy : httpProxy;
        if (entry == null || bypasses(uri.getHost())) {
            return DIRECT;
        }
        return Collections.singletonList(entry.proxy);
    }

    boolean bypasses(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        // URI.getHost() keeps the brackets of an IPv6 literal
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        for (NoProxyEntry noProxyEntry : noProxy) {
            String entry = noProxyEntry.value;
            if ("*".equals(entry)) {
                return true;
            }
            if (entry.contains("*")) {
                if (Pattern.compile(wildcardToRegex(entry)).matcher(h).matches()) {
                    return true;
                }
                continue;
            }
            // A leading dot is a suffix in NO_PROXY. The JDK treats it as a plain name, which matches no host
            if (noProxyEntry.matchesSubdomains && entry.startsWith(".")) {
                if (h.endsWith(entry) || h.equals(entry.substring(1))) {
                    return true;
                }
                continue;
            }
            if (h.equals(entry) || (noProxyEntry.matchesSubdomains && h.endsWith("." + entry))) {
                return true;
            }
        }
        return false;
    }

    private static String wildcardToRegex(String entry) {
        StringBuilder regex = new StringBuilder();
        for (String part : entry.split("\\*", -1)) {
            if (regex.length() > 0) {
                regex.append(".*");
            }
            regex.append(Pattern.quote(part));
        }
        return regex.toString();
    }

    @Override
    public void connectFailed(URI uri, SocketAddress address, IOException e) {
        LOG.warn("Connection to {} through proxy {} failed: {}", uri != null ? uri.getHost() : "?", address, e.getMessage());
    }

    /**
     * Answers a 407 from the proxy with the credentials of the proxy URL, once. A second 407 for
     * the same request means the credentials are wrong, and the call fails instead of looping.
     */
    public Authenticator proxyAuthenticator() {
        return (Route route, Response response) -> {
            if (response.request().header("Proxy-Authorization") != null) {
                return null;
            }
            String header = proxyAuthorizationFor(route != null ? route.address().url().scheme() : null,
                    route != null ? route.proxy() : null);
            if (header == null) {
                return null;
            }
            return response.request().newBuilder().header("Proxy-Authorization", header).build();
        };
    }

    /**
     * The Proxy-Authorization value for the proxy that {@link #select} chose for the destination
     * scheme, or null when that proxy has no credentials. The https and http proxies can share an
     * address with different credentials, so the lookup follows the route, not the address.
     */
    String proxyAuthorizationFor(String scheme, Proxy proxy) {
        ProxyEntry entry = "https".equalsIgnoreCase(scheme) ? httpsProxy : httpProxy;
        if (entry != null && entry.user != null && entry.matches(proxy)) {
            return Credentials.basic(entry.user, entry.password != null ? entry.password : "");
        }
        return null;
    }

    /** A one-line description for the log. Never includes a password. */
    public String describe() {
        if (configurationError != null) {
            return "invalid (" + configurationError + ")";
        }
        if (httpsProxy == null && httpProxy == null) {
            return "none (direct connection)";
        }
        StringBuilder text = new StringBuilder();
        if (httpsProxy != null) {
            text.append("https via ").append(httpsProxy);
        }
        if (httpProxy != null && httpProxy != httpsProxy) {
            text.append(text.length() > 0 ? ", " : "").append("http via ").append(httpProxy);
        }
        if (noProxy.size() > 3) {
            text.append(", no proxy for ").append(noProxy.subList(3, noProxy.size()));
        }
        return text.toString();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String decode(String value) {
        try {
            // URLDecoder follows form rules, where + is a space. In a URL user info + is literal.
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return value;
        }
    }
}
