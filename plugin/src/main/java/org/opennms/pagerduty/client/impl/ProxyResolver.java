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
import okhttp3.HttpUrl;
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
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the HTTP proxy for outgoing calls from the JVM and the process environment, so no
 * proxy settings are needed in the plugin.
 *
 * <p>Precedence for an https URL: {@code https.proxyHost} JVM property, then {@code HTTPS_PROXY}.
 * For an http URL: {@code http.proxyHost}, then {@code HTTP_PROXY}.
 * Upper and lower case variable names are both accepted, upper case first. A proxy variable holds a URL such as
 * {@code http://user:pass@proxy.example.com:3128}; user and password are URL-decoded. Only a
 * plain HTTP proxy is supported: OkHttp does not speak TLS to a proxy. When the first value that is
 * set is an {@code https://} proxy URL or is invalid, the calls that need it stop with an error, see
 * {@link #configurationGuard()}. Without any of these values, the default proxy selector of the JVM
 * applies, for example for {@code socksProxyHost} or {@code java.net.useSystemProxies}.
 * Hosts listed in {@code NO_PROXY} (comma separated, a name or a leading dot also matches
 * subdomains) or {@code http.nonProxyHosts} (pipe separated, exact names or {@code *} wildcards,
 * like the JDK) connect directly, as do localhost addresses.
 */
public final class ProxyResolver extends ProxySelector {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyResolver.class);
    private static final List<Proxy> DIRECT = Collections.singletonList(Proxy.NO_PROXY);
    /** These always connect directly. They are the first entries of the no-proxy list. */
    private static final List<String> LOCAL_HOSTS = Collections.unmodifiableList(Arrays.asList("localhost", "127.*", "::1"));
    // java.net.URI gives no host, user and port when the host name has an underscore
    private static final Pattern UNDERSCORE_AUTHORITY = Pattern.compile("(?:([^@]*)@)?([A-Za-z0-9._-]+)(?::(\\d{0,5}))?");
    private static final Pattern BASIC_CHALLENGE = Pattern.compile("(?:^|,)\\s*Basic(?:[\\s,]|$)", Pattern.CASE_INSENSITIVE);

    // A URL, a user or a port in a JVM host property. A colon is valid only in an IPv6 literal
    private static final Pattern NOT_A_HOST = Pattern.compile(".*[/@?#\\\\\\s].*");
    private static final Pattern IPV6_LITERAL = Pattern.compile("\\[?[0-9A-Fa-f.]*:[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*(%[^\\]]+)?\\]?");

    /** A proxy setting that has a value: the proxy, or the reason why the value cannot be used. */
    static final class ProxySetting {
        final ProxyEntry entry;
        final String error;

        private ProxySetting(ProxyEntry entry, String error) {
            this.entry = entry;
            this.error = error;
        }

        static ProxySetting valid(ProxyEntry entry) {
            return new ProxySetting(entry, null);
        }

        static ProxySetting invalid(String error) {
            return new ProxySetting(null, error);
        }

        @Override
        public String toString() {
            return error != null ? "invalid setting (" + error + ")" : entry.toString();
        }
    }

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
        /** Set only when the value has a wildcard. */
        private final Pattern wildcard;

        NoProxyEntry(String value, boolean matchesSubdomains) {
            this.value = value;
            this.matchesSubdomains = matchesSubdomains;
            this.wildcard = value.contains("*") ? Pattern.compile(wildcardToRegex(value)) : null;
        }

        /** Matches a host name in lower case, or an IP address without brackets. */
        boolean matches(String host) {
            if (wildcard != null) {
                return wildcard.matcher(host).matches();
            }
            // A leading dot is a suffix in NO_PROXY. The JDK treats it as a plain name, which matches no host
            if (matchesSubdomains && value.startsWith(".")) {
                return host.endsWith(value) || host.equals(value.substring(1));
            }
            return host.equals(value) || (matchesSubdomains && host.endsWith("." + value));
        }

        @Override
        public String toString() {
            return value;
        }
    }

    /** The first setting that has a value, or null when there is none. */
    private final ProxySetting httpsProxy;
    private final ProxySetting httpProxy;
    private final List<NoProxyEntry> noProxy;
    /** Selects the proxy when no setting has a value. */
    private final Supplier<ProxySelector> defaultSelector;

    /** Resolves from the system properties and the environment of this JVM. */
    public static ProxyResolver fromEnvironment() {
        return new ProxyResolver(System.getProperties(), System.getenv());
    }

    ProxyResolver(Properties properties, Map<String, String> env) {
        this(properties, env, ProxySelector::getDefault);
    }

    ProxyResolver(Properties properties, Map<String, String> env, Supplier<ProxySelector> defaultSelector) {
        this.httpsProxy = first(fromJvm(properties, "https", 443), fromEnv(env, "HTTPS_PROXY"));
        this.httpProxy = first(fromJvm(properties, "http", 80), fromEnv(env, "HTTP_PROXY"));
        this.noProxy = noProxyList(properties, env);
        this.defaultSelector = defaultSelector;
        for (String scheme : Arrays.asList("https", "http")) {
            String error = configurationError(scheme);
            if (error != null) {
                LOG.error("Proxy setting invalid for {} URLs: {}", scheme, error);
            }
        }
    }

    private ProxySetting settingFor(String scheme) {
        return "https".equalsIgnoreCase(scheme) ? httpsProxy : httpProxy;
    }

    /** Why the proxy setting for this URL scheme cannot be used, or null when it is valid or not set. */
    public String configurationError(String scheme) {
        ProxySetting setting = settingFor(scheme);
        return setting != null ? setting.error : null;
    }

    /**
     * Stops each request that needs an invalid proxy setting. A wrong value must not lead to a
     * direct connection that the network may not allow.
     */
    public Interceptor configurationGuard() {
        return chain -> {
            HttpUrl url = chain.request().url();
            String error = configurationError(url.scheme());
            if (error != null && !bypasses(url.host())) {
                throw new IOException("Proxy setting invalid: " + error + ". Fix the value and restart OpenNMS.");
            }
            return chain.proceed(chain.request());
        };
    }

    private static ProxySetting first(ProxySetting... candidates) {
        for (ProxySetting candidate : candidates) {
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static ProxySetting fromJvm(Properties properties, String scheme, int defaultPort) {
        String source = scheme + ".proxyHost";
        String host = trimToNull(properties.getProperty(source));
        if (host == null) {
            return null;
        }
        if (NOT_A_HOST.matcher(host).matches() || (host.contains(":") && !IPV6_LITERAL.matcher(host).matches())) {
            // The value is never printed, since a URL here can carry the proxy password
            return ProxySetting.invalid(source + " is not a host name or an IP address");
        }
        int port = defaultPort;
        String portValue = trimToNull(properties.getProperty(scheme + ".proxyPort"));
        if (portValue != null) {
            try {
                port = Integer.parseInt(portValue);
            } catch (NumberFormatException e) {
                port = -1;
            }
            if (!isValidPort(port)) {
                return ProxySetting.invalid(scheme + ".proxyPort '" + portValue + "' is not a valid port");
            }
        }
        return ProxySetting.valid(new ProxyEntry(host, port,
                trimToNull(properties.getProperty(scheme + ".proxyUser")),
                properties.getProperty(scheme + ".proxyPassword"),
                source));
    }

    private static ProxySetting fromEnv(Map<String, String> env, String name) {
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
            if (uri.getRawAuthority() == null) {
                return ProxySetting.invalid(source + " has no host");
            }
            if (!"http".equalsIgnoreCase(uri.getScheme())) {
                return ProxySetting.invalid(source + " uses " + uri.getScheme() + "://, only an http:// proxy URL is supported");
            }
            String host = uri.getHost();
            String userInfo = uri.getRawUserInfo();
            int port = uri.getPort();
            if (host == null) {
                Matcher authority = UNDERSCORE_AUTHORITY.matcher(uri.getRawAuthority());
                if (!authority.matches()) {
                    return ProxySetting.invalid(source + " is not a valid proxy URL");
                }
                userInfo = authority.group(1);
                host = authority.group(2);
                String portValue = trimToNull(authority.group(3));
                port = portValue != null ? Integer.parseInt(portValue) : -1;
            }
            if (port == -1) {
                port = 80;
            }
            if (!isValidPort(port)) {
                return ProxySetting.invalid(source + " port " + port + " is not a valid port");
            }
            String user = null;
            String password = null;
            if (userInfo != null) {
                String[] parts = userInfo.split(":", 2);
                user = decode(parts[0]);
                password = parts.length > 1 ? decode(parts[1]) : "";
            }
            return ProxySetting.valid(new ProxyEntry(host, port, user, password, source));
        } catch (IllegalArgumentException e) {
            return ProxySetting.invalid(source + " is not a valid proxy URL");
        }
    }

    private static boolean isValidPort(int port) {
        return port >= 1 && port <= 65535;
    }

    private static List<NoProxyEntry> noProxyList(Properties properties, Map<String, String> env) {
        List<NoProxyEntry> entries = new ArrayList<>();
        for (String local : LOCAL_HOSTS) {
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
        if (bypasses(uri.getHost())) {
            return DIRECT;
        }
        ProxySetting setting = settingFor(uri.getScheme());
        if (setting == null) {
            ProxySelector selector = defaultSelector.get();
            return selector != null ? selector.select(uri) : DIRECT;
        }
        if (setting.error != null) {
            // The guard stops these requests before they get here
            throw new IllegalStateException("Proxy setting invalid: " + setting.error);
        }
        return Collections.singletonList(setting.entry.proxy);
    }

    boolean bypasses(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        // URI.getHost() keeps the brackets of an IPv6 literal
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        for (NoProxyEntry entry : noProxy) {
            if (entry.matches(h)) {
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
        if (uri != null && settingFor(uri.getScheme()) == null) {
            // The default selector chose this proxy, and can use the failure to choose a different one
            ProxySelector selector = defaultSelector.get();
            if (selector != null) {
                selector.connectFailed(uri, address, e);
            }
            return;
        }
        LOG.warn("Connection to {} through proxy {} failed: {}", uri != null ? uri.getHost() : "?", address, e.getMessage());
    }

    /**
     * Answers a 407 from the proxy with the credentials of the proxy URL, once. A second 407 for
     * the same request means the credentials are wrong, and the call fails instead of looping.
     * A proxy that does not offer Basic authentication gets no credentials.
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
            List<String> challenges = response.headers("Proxy-Authenticate");
            if (challenges.stream().noneMatch(challenge -> BASIC_CHALLENGE.matcher(challenge).find())) {
                LOG.warn("The proxy does not offer Basic authentication, the only type that the plugin supports.");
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
        ProxySetting setting = settingFor(scheme);
        ProxyEntry entry = setting != null ? setting.entry : null;
        if (entry != null && entry.user != null && entry.matches(proxy)) {
            return Credentials.basic(entry.user, entry.password != null ? entry.password : "");
        }
        return null;
    }

    /** A one-line description for the log. Never includes a password. */
    public String describe() {
        if (httpsProxy == null && httpProxy == null) {
            return "not set, the JVM default applies";
        }
        StringBuilder text = new StringBuilder();
        text.append("https ").append(httpsProxy != null ? "via " + httpsProxy : "not set, the JVM default applies");
        if (httpProxy != null) {
            text.append(", http via ").append(httpProxy);
        }
        if (noProxy.size() > LOCAL_HOSTS.size()) {
            text.append(", no proxy for ").append(noProxy.subList(LOCAL_HOSTS.size(), noProxy.size()));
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
