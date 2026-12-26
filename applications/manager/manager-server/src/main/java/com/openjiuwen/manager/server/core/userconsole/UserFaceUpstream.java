/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/user_console/user_face_upstream.py.
 *
 * <p>Dynamic user-plane upstream resolution (nginx {@code auth_request} sub-request). The Cookie
 * {@code cluster_id} selects the Gateway upstream reachable from the Manager (HTTP and WS both use
 * {@code instance_info.gateway_host}); without the Cookie, or when the instance has no host configured, the
 * {@code MANAGER_WEB_GATEWAY_*_TARGET} settings are used.
 *
 * <p>The nginx {@code resolver} used by a variable {@code proxy_pass} does <b>not</b> apply the search domains of
 * {@code /etc/resolv.conf}, so short names {@code svc} / {@code svc.ns} fail with "Host not found"; they are
 * expanded to {@code *.svc.cluster.local} FQDNs before being handed out.
 *
 * @since 2026-12-18
 */
@Component
public class UserFaceUpstream {
    /** Cookie carrying the selected cluster id. */
    public static final String CLUSTER_ID_COOKIE = "cluster_id";

    static final String HDR_GATEWAY_HTTP = "X-Gateway-Http-Upstream";

    static final String HDR_GATEWAY_WS = "X-Gateway-Ws-Upstream";

    private static final Logger LOG = LoggerFactory.getLogger(UserFaceUpstream.class);

    private static final long CACHE_TTL_NANOS = 5_000_000_000L;

    /** Python {@code re} matches any Unicode decimal digit with {@code \d}. */
    private static final Pattern IPV4_RE =
            Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$", Pattern.UNICODE_CHARACTER_CLASS);

    private static final Set<String> PUBLIC_TLDS = Set.of(
            "com", "org", "net", "io", "cn", "edu", "gov", "co", "uk", "de", "jp",
            "local", "localhost", "test", "example", "invalid");

    private static final Path SERVICE_ACCOUNT_NAMESPACE =
            Path.of("/var/run/secrets/kubernetes.io/serviceaccount/namespace");

    private final Map<CacheKey, CacheEntry> cache = new ConcurrentHashMap<>();

    private final DbHandler handler;

    private final UserConsoleService userConsoleService;

    private final InstanceServiceModule instanceServiceModule;

    private final Settings settings;

    private final Environment environment;

    private record CacheKey(String userId, String clusterId) {
    }

    private record CacheEntry(long expiresAtNanos, UserFaceUpstreams value) {
    }

    /**
     * Kubernetes DNS context: {@code (default_namespace, dns_suffix)}.
     *
     * @param defaultNs namespace used for single-label hosts
     * @param dnsSuffix e.g. {@code svc.cluster.local}
     */
    public record K8sDnsContext(String defaultNs, String dnsSuffix) {
    }

    /**
     * Creates the resolver.
     *
     * @param handler DB handler
     * @param userConsoleService user console service (admission check)
     * @param instanceServiceModule instance module ({@code get_instance_row})
     * @param settings manager settings
     * @param environment Spring environment (process environment variables)
     */
    public UserFaceUpstream(DbHandler handler, UserConsoleService userConsoleService,
            InstanceServiceModule instanceServiceModule, Settings settings, Environment environment) {
        this.handler = handler;
        this.userConsoleService = userConsoleService;
        this.instanceServiceModule = instanceServiceModule;
        this.settings = settings;
        this.environment = environment;
    }

    /**
     * Returns {@code (default_namespace, dns_suffix)}; empty outside a cluster. Protected so tests can override it
     * (Python tests monkeypatch {@code _k8s_dns_context}).
     *
     * @return DNS context or empty
     */
    protected Optional<K8sDnsContext> k8sDnsContext() {
        String ns = "";
        if (Files.isRegularFile(SERVICE_ACCOUNT_NAMESPACE)) {
            try {
                ns = Files.readString(SERVICE_ACCOUNT_NAMESPACE, StandardCharsets.UTF_8).strip();
            } catch (IOException exc) {
                LOG.debug("cannot read service account namespace: {}", exc.toString());
                ns = "";
            }
        }
        if (ns.isEmpty()) {
            String podNs = environment.getProperty("POD_NAMESPACE");
            String namespace = environment.getProperty("NAMESPACE");
            String chosen = podNs != null && !podNs.isEmpty() ? podNs : namespace;
            ns = (chosen == null ? "" : chosen).strip();
        }
        if (ns.isEmpty()) {
            return Optional.empty();
        }
        String domainRaw = environment.getProperty("KUBERNETES_CLUSTER_DOMAIN");
        String domain = stripDots((domainRaw == null || domainRaw.isEmpty() ? "cluster.local" : domainRaw).strip());
        return Optional.of(new K8sDnsContext(ns, "svc." + domain));
    }

    private static String stripDots(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '.') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == '.') {
            end--;
        }
        return value.substring(start, end);
    }

    /**
     * Expands a short Kubernetes host name to an FQDN usable by the nginx resolver.
     *
     * @param hostname host name
     * @param defaultNs default namespace
     * @param dnsSuffix DNS suffix, e.g. {@code svc.cluster.local}
     * @return expanded host name (unchanged when not a short service name)
     */
    public static String expandK8sHostname(String hostname, String defaultNs, String dnsSuffix) {
        String host = rstripDots((hostname == null ? "" : hostname).strip());
        if (host.isEmpty() || IPV4_RE.matcher(host).matches() || host.startsWith("[")) {
            return host;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(lower) || "127.0.0.1".equals(lower) || lower.endsWith(".cluster.local")) {
            return host;
        }
        if (lower.endsWith("." + dnsSuffix)) {
            return host;
        }
        String[] labels = host.split("\\.", -1);
        if (labels.length == 1) {
            return host + "." + defaultNs + "." + dnsSuffix;
        }
        if (labels.length == 2 && !PUBLIC_TLDS.contains(labels[1].toLowerCase(Locale.ROOT))) {
            // svc.ns -> svc.ns.svc.cluster.local
            return host + "." + dnsSuffix;
        }
        return host;
    }

    private static String rstripDots(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '.') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Normalizes a value to an http(s) origin usable by nginx {@code proxy_pass} (no trailing slash), expanding
     * short Kubernetes service names when running inside a cluster.
     *
     * @param raw configured upstream
     * @return normalized upstream, or an empty string
     */
    public String coerceHttpUpstream(String raw) {
        return coerceHttpUpstream(raw, k8sDnsContext());
    }

    /**
     * {@link #coerceHttpUpstream(String)} with an explicit DNS context.
     *
     * @param raw configured upstream
     * @param ctx Kubernetes DNS context, empty outside a cluster
     * @return normalized upstream, or an empty string
     */
    public static String coerceHttpUpstream(String raw, Optional<K8sDnsContext> ctx) {
        String url = rstripSlashes((raw == null ? "" : raw).strip());
        if (url.isEmpty()) {
            return "";
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("ws://")) {
            url = "http://" + url.substring(5);
        } else if (lower.startsWith("wss://")) {
            url = "https://" + url.substring(6);
        } else if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            url = "http://" + url;
        }
        if (ctx.isEmpty()) {
            return url;
        }
        PyUrl parsed = PyUrl.parse(url);
        Optional<String> hostname = parsed.hostname();
        if (hostname.isEmpty()) {
            return url;
        }
        String expanded = expandK8sHostname(hostname.get(), ctx.get().defaultNs(), ctx.get().dnsSuffix());
        if (expanded.equals(hostname.get())) {
            return url;
        }
        // Keep the port; userinfo is generally unused.
        String netloc = expanded;
        int port = parsed.port();
        if (port != 0) {
            netloc = expanded + ":" + port;
        }
        return rstripSlashes(parsed.unparseWithNetloc(netloc));
    }

    private static String rstripSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Minimal {@code urllib.parse.urlparse} / {@code urlunparse} for {@code scheme://netloc...} URLs.
     */
    private record PyUrl(String scheme, String netloc, String path, String params, String query, String fragment) {
        static PyUrl parse(String url) {
            int colon = url.indexOf(':');
            String scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
            String rest = url.substring(colon + 1);
            String netloc = "";
            if (rest.startsWith("//")) {
                int end = rest.length();
                for (char delim : new char[] {'/', '?', '#'}) {
                    int idx = rest.indexOf(delim, 2);
                    if (idx >= 0 && idx < end) {
                        end = idx;
                    }
                }
                netloc = rest.substring(2, end);
                rest = rest.substring(end);
            }
            String fragment = "";
            int hash = rest.indexOf('#');
            if (hash >= 0) {
                fragment = rest.substring(hash + 1);
                rest = rest.substring(0, hash);
            }
            String query = "";
            int q = rest.indexOf('?');
            if (q >= 0) {
                query = rest.substring(q + 1);
                rest = rest.substring(0, q);
            }
            String params = "";
            int slash = rest.lastIndexOf('/');
            int semi = slash >= 0 ? rest.indexOf(';', slash) : rest.indexOf(';');
            if (semi >= 0) {
                params = rest.substring(semi + 1);
                rest = rest.substring(0, semi);
            }
            return new PyUrl(scheme, netloc, rest, params, query, fragment);
        }

        /** Host and port parts of the netloc (Python {@code _hostinfo}). */
        private String[] hostInfo() {
            String hostinfo = netloc.substring(netloc.lastIndexOf('@') + 1);
            int open = hostinfo.indexOf('[');
            String host;
            String port;
            if (open >= 0) {
                String bracketed = hostinfo.substring(open + 1);
                int close = bracketed.indexOf(']');
                host = close >= 0 ? bracketed.substring(0, close) : bracketed;
                String after = close >= 0 ? bracketed.substring(close + 1) : "";
                int c = after.indexOf(':');
                port = c >= 0 ? after.substring(c + 1) : "";
            } else {
                int c = hostinfo.indexOf(':');
                host = c >= 0 ? hostinfo.substring(0, c) : hostinfo;
                port = c >= 0 ? hostinfo.substring(c + 1) : "";
            }
            return new String[] {host, port};
        }

        Optional<String> hostname() {
            String host = hostInfo()[0];
            if (host.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(host.toLowerCase(Locale.ROOT));
        }

        /** Python {@code .port}; 0 when absent (both are falsy for the caller). */
        int port() {
            String port = hostInfo()[1];
            if (port.isEmpty()) {
                return 0;
            }
            if (!port.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
                throw new IllegalArgumentException("Port could not be cast to integer value as '" + port + "'");
            }
            int value;
            try {
                value = Integer.parseInt(port);
            } catch (NumberFormatException exc) {
                throw new IllegalArgumentException("Port out of range 0-65535", exc);
            }
            if (value > 65535) {
                throw new IllegalArgumentException("Port out of range 0-65535");
            }
            return value;
        }

        String unparseWithNetloc(String newNetloc) {
            StringBuilder sb = new StringBuilder();
            sb.append(scheme).append("://").append(newNetloc);
            String p = path;
            if (!p.isEmpty() && !p.startsWith("/")) {
                p = "/" + p;
            }
            sb.append(p);
            if (!params.isEmpty()) {
                sb.append(';').append(params);
            }
            if (!query.isEmpty()) {
                sb.append('?').append(query);
            }
            if (!fragment.isEmpty()) {
                sb.append('#').append(fragment);
            }
            return sb.toString();
        }
    }

    private UserFaceUpstreams defaults() {
        return new UserFaceUpstreams(
                coerceHttpUpstream(settings.managerWebGatewayHttpTarget()),
                coerceHttpUpstream(settings.managerWebGatewayWsTarget()));
    }

    private String pick(Object configured, String fallback) {
        String coerced = coerceHttpUpstream(configured == null ? "" : String.valueOf(configured));
        return coerced.isEmpty() ? fallback : coerced;
    }

    private Optional<UserFaceUpstreams> cacheGet(CacheKey key) {
        CacheEntry hit = cache.get(key);
        if (hit == null) {
            return Optional.empty();
        }
        if (hit.expiresAtNanos() - System.nanoTime() <= 0) {
            cache.remove(key, hit);
            return Optional.empty();
        }
        return Optional.of(hit.value());
    }

    private void cacheSet(CacheKey key, UserFaceUpstreams value) {
        cache.put(key, new CacheEntry(System.nanoTime() + CACHE_TTL_NANOS, value));
    }

    /**
     * Clears the resolution cache (used by tests).
     */
    public void clearUserFaceUpstreamCache() {
        cache.clear();
    }

    /**
     * Resolves the Gateway upstreams the current request should be proxied to; without a Cookie the defaults are
     * returned.
     *
     * <p>{@code bypassAdmission=true} skips the {@code instance_grant} admission check; it is only for privileged
     * callers such as {@code platform_admin}, who need to read gateway-api resources (team quota policies etc.)
     * across all instances and must not be blocked by the per-instance grant table.
     *
     * @param userId user id
     * @param groups JWT organization ids or null
     * @param clusterId Cookie {@code cluster_id} or null
     * @param bypassAdmission skip the admission check
     * @return resolved upstreams
     * @throws SecurityException the Cookie points to an instance the user may not access (Python
     *     {@code PermissionError})
     * @throws NoSuchElementException the Cookie points to an instance that does not exist (Python
     *     {@code LookupError}). {@code bypassAdmission} does not change this: a missing instance row still fails
     *     closed (403) so requests are never silently routed to the default cluster's upstream (issue #124
     *     review #4).
     */
    public UserFaceUpstreams resolveUserFaceUpstreams(String userId, List<?> groups, String clusterId,
            boolean bypassAdmission) {
        UserFaceUpstreams defaults = defaults();
        String jid = clusterId == null ? "" : clusterId.strip();
        String uid = userId == null ? "" : userId.strip();
        // Cache only upstream mappings, not authorization decisions: grants may be revoked/disabled/expired and a
        // refreshed token can have different groups.
        if (!jid.isEmpty() && !bypassAdmission) {
            boolean admitted = userConsoleService.userCanAccessInstance(uid, jid, groups);
            if (!admitted) {
                throw new SecurityException("instance not admitted: " + jid);
            }
        }
        CacheKey cacheKey = new CacheKey(uid, jid);
        Optional<UserFaceUpstreams> cached = cacheGet(cacheKey);
        if (cached.isPresent()) {
            LOG.info("user_face_upstream_cache_hit user_id={} cluster_id={} gateway_http={} gateway_ws={}",
                    uid, jid.isEmpty() ? null : jid, cached.get().gatewayHttp(), cached.get().gatewayWs());
            return cached.get();
        }

        if (jid.isEmpty()) {
            cacheSet(cacheKey, defaults);
            LOG.info("user_face_upstream_defaults user_id={} gateway_http={} gateway_ws={}",
                    uid, defaults.gatewayHttp(), defaults.gatewayWs());
            return defaults;
        }

        Optional<Map<String, Object>> row = instanceServiceModule.getInstanceRow(handler, jid);
        if (row.isEmpty()) {
            // Fail closed (issue #124 review #4): when the Cookie points to an instance missing from the manager
            // database, raise LookupError (router maps it to 403) even for platform_admin. Falling back to the
            // defaults would silently route the request to the upstream of the default cluster (the first cluster
            // in the manager database), not the one the Cookie selected; later admin reads/writes would hit the
            // wrong cluster. Asking the admin to reselect an instance or create the instance row first is safer.
            throw new NoSuchElementException("instance not found: " + jid);
        }

        Object rawGateway = row.get().get("gateway_host");
        UserFaceUpstreams resolved = new UserFaceUpstreams(
                pick(rawGateway, defaults.gatewayHttp()),
                pick(rawGateway, defaults.gatewayWs()));
        if (resolved.gatewayHttp().isEmpty() || resolved.gatewayWs().isEmpty()) {
            throw new NoSuchElementException("instance upstream incomplete: " + jid);
        }

        cacheSet(cacheKey, resolved);
        LOG.info("user_face_upstream_resolved user_id={} cluster_id={} raw_gateway_host={} gateway_http={} "
                + "gateway_ws={}", uid, jid, rawGateway, resolved.gatewayHttp(), resolved.gatewayWs());
        return resolved;
    }
}
