/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.IOException;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of the {@code trust_env=True} proxy handling of httpx 0.28 ({@code httpx/_utils.py}
 * {@code get_environment_proxies} and {@code URLPattern}; code repository, https://github.com/encode/httpx) on top
 * of CPython {@code urllib.request.getproxies_environment}.
 *
 * <p>A {@link ProxySelector} for {@link java.net.http.HttpClient} that reads {@code HTTP_PROXY},
 * {@code HTTPS_PROXY}, {@code ALL_PROXY} and {@code NO_PROXY} (any case; a lower-case variable wins, and an empty
 * lower-case variable removes the entry) exactly like an httpx client created with the default
 * {@code trust_env=True}:
 * <ul>
 *   <li>proxy keys {@code http://}, {@code https://}, {@code all://}; a proxy value without a scheme gets
 *   {@code http://};</li>
 *   <li>{@code NO_PROXY=*} disables every proxy; {@code example.com} bypasses {@code example.com} and its
 *   subdomains, {@code .example.com} only the subdomains; IPv4/IPv6 addresses and {@code localhost} match
 *   exactly; an entry with {@code ://} is a full URL pattern. CIDR ranges are not supported (httpx matches
 *   {@code 10.0.0.0/8} as the single host {@code 10.0.0.0});</li>
 *   <li>the most specific pattern wins (with a port, then longer host, then longer scheme), as in httpx;</li>
 *   <li>{@code REQUEST_METHOD} set (CGI) drops the {@code http} proxy (CVE-2016-1000110 guard of urllib).</li>
 * </ul>
 *
 * <p>Differences, by necessity: the JDK client speaks only to plain HTTP proxies, so an {@code https://} or
 * {@code socks5://} proxy URL makes every request through this selector fail (httpx would use them; a failed
 * request is what httpx gives for an unknown proxy scheme). Credentials in the proxy URL are answered on a 407
 * challenge through {@link #authenticator()} rather than sent up front. Only process environment variables are
 * read; urllib's macOS/Windows system proxy fallback is not ported. Clients that Python creates with
 * {@code trust_env=False} must use {@link java.net.http.HttpClient.Builder#NO_PROXY} instead.
 */
public final class EnvProxySelector extends ProxySelector {

    private static final Logger LOG = LoggerFactory.getLogger(EnvProxySelector.class);

    private static final String PROXY_SUFFIX = "_proxy";

    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    private static final Pattern DIGITS = Pattern.compile("^\\d+$");

    /** Longest port text that fits an {@code int}; httpx accepts longer ones in patterns, which never match. */
    private static final int MAX_PORT_DIGITS = 9;

    private static final List<Proxy> DIRECT = List.of(Proxy.NO_PROXY);

    private final List<Mount> mounts;

    private EnvProxySelector(List<Mount> mounts) {
        List<Mount> sorted = new ArrayList<>(mounts);
        // httpx sorts the mounts by URLPattern.priority; Python's sort is stable, so is List.sort.
        sorted.sort(Comparator.comparingInt(Mount::portPriority)
                .thenComparingInt(m -> -m.pattern().host().length())
                .thenComparingInt(m -> -m.pattern().scheme().length()));
        this.mounts = List.copyOf(sorted);
    }

    /**
     * Selector for the process environment ({@link System#getenv()}).
     *
     * @return the selector
     */
    public static EnvProxySelector fromSystemEnv() {
        return fromEnv(System.getenv());
    }

    /**
     * Selector for an explicit environment (tests inject a map).
     *
     * @param env environment variables
     * @return the selector
     */
    public static EnvProxySelector fromEnv(Map<String, String> env) {
        Map<String, String> info = environmentProxies(env);
        List<Mount> mounts = new ArrayList<>();
        for (String scheme : List.of("http", "https", "all")) {
            String value = info.get(scheme);
            if (value != null && !value.isEmpty()) {
                String url = value.contains("://") ? value : "http://" + value;
                mounts.add(new Mount(UrlPattern.parse(scheme + "://"), Optional.of(ProxyTarget.parse(url))));
            }
        }
        for (String raw : info.getOrDefault("no", "").split(",", -1)) {
            String hostname = raw.strip();
            if ("*".equals(hostname)) {
                return new EnvProxySelector(List.of());
            }
            if (hostname.isEmpty()) {
                continue;
            }
            String key;
            if (hostname.contains("://")) {
                key = hostname;
            } else if (isIpv4(hostname)) {
                key = "all://" + hostname;
            } else if (isIpv6(hostname)) {
                key = "all://[" + hostname + "]";
            } else if ("localhost".equals(hostname.toLowerCase(Locale.ROOT))) {
                key = "all://" + hostname;
            } else {
                key = "all://*" + hostname;
            }
            mounts.add(new Mount(UrlPattern.parse(key), Optional.empty()));
        }
        return new EnvProxySelector(mounts);
    }

    /**
     * CPython {@code urllib.request.getproxies_environment}: {@code <scheme>_proxy} variables of any case, then the
     * lower-case ones again so they win (an empty lower-case value removes the entry).
     *
     * @param env environment variables
     * @return scheme (lower case, {@code no} for {@code NO_PROXY}) to value
     */
    static Map<String, String> environmentProxies(Map<String, String> env) {
        Map<String, String> proxies = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : env.entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            String value = entry.getValue();
            if (value != null && !value.isEmpty() && name.endsWith(PROXY_SUFFIX)) {
                proxies.put(name.substring(0, name.length() - PROXY_SUFFIX.length()), value);
            }
        }
        if (env.containsKey("REQUEST_METHOD")) {
            proxies.remove("http");
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            String name = entry.getKey();
            if (name.endsWith(PROXY_SUFFIX)) {
                String scheme = name.toLowerCase(Locale.ROOT).substring(0, name.length() - PROXY_SUFFIX.length());
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    proxies.put(scheme, value);
                } else {
                    proxies.remove(scheme);
                }
            }
        }
        return proxies;
    }

    /**
     * Whether no proxy is configured at all (every request goes direct).
     *
     * @return {@code true} when no proxy mount exists
     */
    public boolean isDirectOnly() {
        return mounts.stream().allMatch(m -> m.target().isEmpty());
    }

    /**
     * Proxies for a request URI (httpx {@code _transport_for_url}: the first matching mount, direct when none or
     * when a {@code NO_PROXY} pattern matches first).
     *
     * @param uri request URI
     * @return one proxy, {@link Proxy#NO_PROXY} for a direct connection
     * @throws IllegalStateException when the matching proxy URL has a scheme the JDK client cannot use
     */
    @Override
    public List<Proxy> select(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("uri must not be null");
        }
        for (Mount mount : mounts) {
            if (mount.pattern().matches(uri)) {
                return mount.target().map(ProxyTarget::toProxies).orElse(DIRECT);
            }
        }
        return DIRECT;
    }

    /**
     * httpx does not fall back to another route after a proxy failure; nothing to record.
     *
     * @param uri request URI
     * @param sa proxy address
     * @param ioe failure
     */
    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        LOG.debug("proxy connect failed: uri={} proxy={} error={}", uri, sa, ioe.getMessage());
    }

    /**
     * Authenticator answering proxy challenges with the credentials of the proxy URLs ({@code user:pass@}).
     *
     * @return the authenticator, empty when no proxy URL carries credentials
     */
    public Optional<Authenticator> authenticator() {
        List<ProxyTarget> withCredentials = new ArrayList<>();
        for (Mount mount : mounts) {
            mount.target().filter(t -> t.user() != null).ifPresent(withCredentials::add);
        }
        if (withCredentials.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                if (getRequestorType() != RequestorType.PROXY) {
                    return super.getPasswordAuthentication();
                }
                for (ProxyTarget target : withCredentials) {
                    if (target.host().equalsIgnoreCase(getRequestingHost())
                            && target.port() == getRequestingPort()) {
                        return new PasswordAuthentication(target.user(), target.password().toCharArray());
                    }
                }
                return super.getPasswordAuthentication();
            }
        });
    }

    private static boolean isIpv4(String hostname) {
        return IPV4.matcher(hostname.split("/", -1)[0]).matches();
    }

    private static boolean isIpv6(String hostname) {
        String head = hostname.split("/", -1)[0];
        if (!head.contains(":") || !head.matches("[0-9A-Fa-f:.%a-zA-Z]+")) {
            return false;
        }
        try {
            URI parsed = new URI("http://[" + head + "]/");
            return parsed.getHost() != null;
        } catch (URISyntaxException exc) {
            return false;
        }
    }

    /**
     * Port text of a URL pattern. httpx keeps out-of-range ports in a {@code NO_PROXY} pattern (it then never
     * matches a request), so an overlong one becomes {@link Integer#MAX_VALUE}, which no request port equals.
     */
    private static Integer parsePort(String text) {
        return text.length() > MAX_PORT_DIGITS ? Integer.valueOf(Integer.MAX_VALUE) : Integer.valueOf(text);
    }

    /** Python {@code URL.port}: the default port of http/https counts as no port. */
    private static Integer normalizedPort(String scheme, int port) {
        if (port < 0 || ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) {
            return null;
        }
        return port;
    }

    private static String normalizedHost(String host) {
        if (host == null) {
            return "";
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[") && lower.endsWith("]")) {
            return lower.substring(1, lower.length() - 1);
        }
        return lower;
    }

    /**
     * One httpx mount: a URL pattern and its proxy ({@code None} in Python, empty here, means direct).
     *
     * @param pattern URL pattern
     * @param target proxy, empty for a {@code NO_PROXY} entry
     */
    private record Mount(UrlPattern pattern, Optional<ProxyTarget> target) {

        int portPriority() {
            return pattern.port() == null ? 1 : 0;
        }
    }

    /**
     * httpx {@code URLPattern}.
     *
     * @param scheme scheme, empty for {@code all}
     * @param host host, empty for any host
     * @param port port, {@code null} for any port
     * @param hostRegex host matcher, {@code null} when any host matches
     */
    private record UrlPattern(String scheme, String host, Integer port, Pattern hostRegex) {

        static UrlPattern parse(String pattern) {
            int sep = pattern.indexOf("://");
            String rawScheme = pattern.substring(0, sep).toLowerCase(Locale.ROOT);
            String rest = pattern.substring(sep + 3);
            int slash = rest.indexOf('/');
            String authority = slash >= 0 ? rest.substring(0, slash) : rest;
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            String rawHost = authority;
            Integer port = null;
            if (authority.startsWith("[")) {
                int close = authority.indexOf(']');
                rawHost = close > 0 ? authority.substring(1, close) : authority.substring(1);
                String tail = close > 0 ? authority.substring(close + 1) : "";
                if (tail.startsWith(":") && DIGITS.matcher(tail.substring(1)).matches()) {
                    port = parsePort(tail.substring(1));
                }
            } else {
                int colon = authority.lastIndexOf(':');
                if (colon >= 0 && DIGITS.matcher(authority.substring(colon + 1)).matches()) {
                    port = parsePort(authority.substring(colon + 1));
                    rawHost = authority.substring(0, colon);
                } else if (colon >= 0 && colon == authority.length() - 1) {
                    rawHost = authority.substring(0, colon);
                }
            }
            String hostValue = rawHost.toLowerCase(Locale.ROOT);
            Integer normalized = port == null ? null : normalizedPort(rawScheme, port);
            String scheme = "all".equals(rawScheme) ? "" : rawScheme;
            String host = "*".equals(hostValue) ? "" : hostValue;
            Pattern regex;
            if (hostValue.isEmpty() || "*".equals(hostValue)) {
                regex = null;
            } else if (hostValue.startsWith("*.")) {
                regex = Pattern.compile("^.+\\." + Pattern.quote(hostValue.substring(2)) + "$");
            } else if (hostValue.startsWith("*")) {
                regex = Pattern.compile("^(.+\\.)?" + Pattern.quote(hostValue.substring(1)) + "$");
            } else {
                regex = Pattern.compile("^" + Pattern.quote(hostValue) + "$");
            }
            return new UrlPattern(scheme, host, normalized, regex);
        }

        boolean matches(URI uri) {
            String otherScheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.isEmpty() && !scheme.equals(otherScheme)) {
                return false;
            }
            if (!host.isEmpty() && hostRegex != null && !hostRegex.matcher(normalizedHost(uri.getHost())).find()) {
                return false;
            }
            return port == null || port.equals(normalizedPort(otherScheme, uri.getPort()));
        }
    }

    /**
     * A proxy URL from the environment.
     *
     * @param url original URL (for error messages, credentials removed)
     * @param scheme proxy scheme
     * @param host proxy host
     * @param port proxy port (scheme default when absent)
     * @param user user name, {@code null} when none
     * @param password password, empty when none
     */
    private record ProxyTarget(String url, String scheme, String host, int port, String user, String password) {

        static ProxyTarget parse(String url) {
            URI uri;
            try {
                uri = new URI(url);
            } catch (URISyntaxException exc) {
                return new ProxyTarget("<invalid proxy URL>", "", "", -1, null, "");
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = normalizedHost(uri.getHost());
            int port = uri.getPort() >= 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
            String user = null;
            String password = "";
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null) {
                int colon = userInfo.indexOf(':');
                user = unquote(colon >= 0 ? userInfo.substring(0, colon) : userInfo);
                password = colon >= 0 ? unquote(userInfo.substring(colon + 1)) : "";
            }
            String shown = scheme + "://" + host + ":" + port;
            return new ProxyTarget(shown, scheme, host, port, user, password);
        }

        List<Proxy> toProxies() {
            if (!"http".equals(scheme) || host.isEmpty()) {
                throw new IllegalStateException("Unsupported proxy URL for the JDK HTTP client: " + url
                        + " (only http:// proxies are supported)");
            }
            return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port)));
        }

        private static String unquote(String text) {
            return URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8);
        }
    }
}
