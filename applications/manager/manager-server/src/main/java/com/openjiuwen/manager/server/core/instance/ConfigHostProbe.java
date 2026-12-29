/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.security.ManagerLinkMTLSConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import javax.net.ssl.SSLContext;

/**
 * Port of manager_server/core/instance/config_host_probe.py.
 *
 * <p>Probes whether the Gateway / Runtime of an instance is reachable when the instance is created or updated.
 *
 * <ul>
 *   <li>gateway: {@code GET {base}/api/health} (Gateway Config Receiver), expects a non 4xx/5xx status</li>
 *   <li>runtime: {@code GET {base}/healthz} (agent_runtime {@code _register_healthz}), expects a non 4xx/5xx status
 *       and a JSON body whose {@code ok} is not {@code false}</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@Component
public class ConfigHostProbe {
    /** Gateway Config Receiver health path. */
    static final String GATEWAY_HEALTH_PATH = "/api/health";

    /** Agent Runtime health path. */
    static final String RUNTIME_HEALTH_PATH = "/healthz";

    /** Python {@code _DEFAULT_TIMEOUT} in seconds. */
    public static final double DEFAULT_TIMEOUT = 5.0;

    private static final Logger LOG = LoggerFactory.getLogger(ConfigHostProbe.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int DETAIL_LIMIT = 300;

    private static final int HTTP_ERROR_STATUS = 400;

    private final DevMode devMode;

    /**
     * Creates the bean.
     *
     * @param devMode local offline development switch ({@code offline_dev_enabled})
     */
    public ConfigHostProbe(DevMode devMode) {
        this.devMode = devMode;
    }

    /**
     * Whether the Runtime is probed. {@code AGENT_RUNTIME_DEPLOY_MODE=off} skips the Runtime probe (AgentServer is
     * pre-started statically and there is no Runtime component). When unset the probe stays enabled (the full
     * deployment tool does not inject the variable; behaviour is unchanged from history).
     *
     * @return false only when {@code AGENT_RUNTIME_DEPLOY_MODE} is {@code off} (case-insensitive, trimmed)
     */
    public static boolean runtimeProbeEnabled() {
        String mode = System.getenv("AGENT_RUNTIME_DEPLOY_MODE");
        return !"off".equals((mode == null ? "" : mode).strip().toLowerCase(Locale.ROOT));
    }

    private static String healthPath(String side) {
        if ("gateway".equals(side)) {
            return GATEWAY_HEALTH_PATH;
        }
        return RUNTIME_HEALTH_PATH;
    }

    /**
     * Health-checks a base URL with the default timeout.
     *
     * @param baseUrl base URL
     * @param side {@code gateway} or {@code runtime}
     * @throws IllegalArgumentException when the host is unreachable or unhealthy
     */
    public void probeConfigHost(String baseUrl, String side) {
        probeConfigHost(baseUrl, side, DEFAULT_TIMEOUT);
    }

    /**
     * Health-checks a base URL; raises when it is not reachable.
     *
     * @param baseUrl base URL
     * @param side {@code gateway} or {@code runtime}
     * @param timeout timeout in seconds
     * @throws IllegalArgumentException when the host is unreachable or unhealthy (Python {@code ValueError})
     */
    public void probeConfigHost(String baseUrl, String side, double timeout) {
        String base = stripTrailingSlash(baseUrl == null ? "" : baseUrl.strip());
        if (base.isEmpty()) {
            throw new IllegalArgumentException(side + " host is empty");
        }
        ManagerLinkMTLSConfig linkMtls = ManagerLinkMTLSConfig.fromEnv();
        SSLContext sslContext = null;
        if ("gateway".equals(side) || "runtime".equals(side)) {
            base = linkMtls.resolveEndpoint(base, side);
            sslContext = verifyContext(linkMtls.healthClientKwargs());
        }
        if (!(base.startsWith("http://") || base.startsWith("https://"))) {
            throw new IllegalArgumentException(side + " host must be an http(s) URL, got " + pyRepr(baseUrl));
        }

        String url = base + healthPath(side);
        HttpResponse<String> resp;
        try {
            resp = get(url, timeout, sslContext);
        } catch (IOException | IllegalArgumentException exc) {
            throw new IllegalArgumentException(side + " health check failed url=" + url + ": " + describe(exc), exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException(side + " health check failed url=" + url + ": " + describe(exc), exc);
        }

        if (resp.statusCode() >= HTTP_ERROR_STATUS) {
            String text = resp.body() == null ? "" : resp.body();
            String detail = text.substring(0, Math.min(DETAIL_LIMIT, text.length()));
            Object body = parseJson(text);
            if (body instanceof Map) {
                Map<?, ?> map = (Map<?, ?>) body;
                Object picked = truthy(map.get("detail")) ? map.get("detail") : map.get("message");
                detail = truthy(picked) ? pyStr(picked) : detail;
            }
            throw new IllegalArgumentException(side + " health check rejected status=" + resp.statusCode() + " url="
                    + url + " detail=" + pyRepr(detail));
        }

        if ("runtime".equals(side)) {
            Object body = parseJson(resp.body());
            if (body instanceof Map && Boolean.FALSE.equals(((Map<?, ?>) body).get("ok"))) {
                throw new IllegalArgumentException("runtime health check not ready url=" + url + " body="
                        + pyRepr(body));
            }
        }
    }

    /**
     * Whether the health check succeeds, with the default timeout.
     *
     * @param baseUrl base URL
     * @param side {@code gateway} or {@code runtime}
     * @return true when healthy; false on failure (never raises)
     */
    public boolean checkConfigHostAlive(String baseUrl, String side) {
        return checkConfigHostAlive(baseUrl, side, DEFAULT_TIMEOUT);
    }

    /**
     * Whether the health check succeeds (returns false on failure, never raises).
     *
     * @param baseUrl base URL
     * @param side {@code gateway} or {@code runtime}
     * @param timeout timeout in seconds
     * @return true when healthy; always false in local offline development mode
     */
    public boolean checkConfigHostAlive(String baseUrl, String side, double timeout) {
        if (devMode.offlineDevEnabled()) {
            return false;
        }
        try {
            probeConfigHost(baseUrl, side, timeout);
            return true;
        } catch (IllegalArgumentException exc) {
            LOG.debug("{} health check failed: {}", side, exc.getMessage());
            return false;
        }
    }

    /**
     * Probes the non-empty Gateway / Runtime hosts in order with the default timeout.
     *
     * @param gatewayHost gateway base URL or null
     * @param runtimeHost runtime base URL or null
     * @throws IllegalArgumentException when any probe fails
     */
    public void requireConfigHostsReachable(String gatewayHost, String runtimeHost) {
        requireConfigHostsReachable(gatewayHost, runtimeHost, DEFAULT_TIMEOUT);
    }

    /**
     * Probes the non-empty Gateway / Runtime hosts in order; any failure raises.
     *
     * @param gatewayHost gateway base URL or null
     * @param runtimeHost runtime base URL or null
     * @param timeout timeout in seconds
     * @throws IllegalArgumentException when any probe fails
     */
    public void requireConfigHostsReachable(String gatewayHost, String runtimeHost, double timeout) {
        if (devMode.offlineDevEnabled()) {
            String[][] hosts = {{"gateway", gatewayHost}, {"runtime", runtimeHost}};
            for (String[] pair : hosts) {
                String side = pair[0];
                String host = pair[1];
                if (host != null && !host.isEmpty() && !isHttpUrlWithHost(host.strip())) {
                    throw new IllegalArgumentException(side + " host must be an http(s) URL");
                }
            }
            LOG.warn("[LocalOffline] reachability validation skipped; components remain unverified");
            return;
        }
        if (gatewayHost != null && !gatewayHost.isEmpty()) {
            probeConfigHost(gatewayHost, "gateway", timeout);
        }
        if (runtimeHost != null && !runtimeHost.isEmpty()) {
            probeConfigHost(runtimeHost, "runtime", timeout);
        }
    }

    /**
     * Python {@code parsed.scheme in {"http", "https"} and parsed.hostname} for {@code parsed = urlsplit(host)}.
     * Follows the CPython splitting rules (scheme before the first colon, netloc after {@code //} up to the first
     * {@code /?#}, hostname after the last {@code @} without the port) instead of {@link URI}, which rejects strings
     * urlsplit accepts.
     */
    static boolean isHttpUrlWithHost(String host) {
        String url = host;
        String scheme = "";
        int colon = url.indexOf(':');
        if (colon > 0 && isSchemeText(url.substring(0, colon))) {
            scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
            url = url.substring(colon + 1);
        }
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
        }
        if (!url.startsWith("//")) {
            return false;
        }
        int end = url.length();
        for (char delim : new char[] {'/', '?', '#'}) {
            int idx = url.indexOf(delim, 2);
            if (idx >= 0 && idx < end) {
                end = idx;
            }
        }
        String netloc = url.substring(2, end);
        String hostinfo = netloc.substring(netloc.lastIndexOf('@') + 1);
        String hostname;
        int open = hostinfo.indexOf('[');
        if (open >= 0) {
            String bracketed = hostinfo.substring(open + 1);
            int close = bracketed.indexOf(']');
            hostname = close >= 0 ? bracketed.substring(0, close) : bracketed;
        } else {
            int sep = hostinfo.indexOf(':');
            hostname = sep >= 0 ? hostinfo.substring(0, sep) : hostinfo;
        }
        return !hostname.isEmpty();
    }

    /** CPython {@code urlsplit} scheme rule: an ASCII letter followed by letters, digits, {@code +-.}. */
    private static boolean isSchemeText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean alpha = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            boolean other = (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
            if (!(alpha || (i > 0 && other))) {
                return false;
            }
        }
        return true;
    }

    static HttpResponse<String> get(String url, double timeout, SSLContext sslContext)
            throws IOException, InterruptedException {
        Duration duration = Duration.ofMillis(Math.max(1L, Math.round(timeout * 1000.0)));
        // trust_env=False: no proxy from the environment.
        HttpClient.Builder builder = HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(duration)
                .followRedirects(HttpClient.Redirect.NEVER);
        if (sslContext != null) {
            builder.sslContext(sslContext);
        }
        HttpClient client = builder.build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(duration).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Extracts the {@code verify} SSL context of httpx client kwargs (absent when mTLS is not enforced). */
    static SSLContext verifyContext(Map<String, ?> kwargs) {
        Object verify = kwargs == null ? null : kwargs.get("verify");
        return verify instanceof SSLContext ? (SSLContext) verify : null;
    }

    static String stripTrailingSlash(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    /** Python {@code resp.json()} returning null when the body is not JSON. */
    static Object parseJson(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(text, Object.class);
        } catch (JsonProcessingException exc) {
            return null;
        }
    }

    static String describe(Exception exc) {
        String message = exc.getMessage();
        return message == null ? exc.getClass().getSimpleName() : message;
    }

    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /** Python {@code str(value)} for JSON values. */
    static String pyStr(Object value) {
        if (value instanceof String) {
            return (String) value;
        }
        return pyRepr(value);
    }

    /** Python {@code repr(value)} for JSON values (str, bool, None, numbers, dict, list). */
    static String pyRepr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        if (value instanceof String) {
            return reprString((String) value);
        }
        if (value instanceof Map) {
            StringBuilder out = new StringBuilder("{");
            Iterator<? extends Map.Entry<?, ?>> it = ((Map<?, ?>) value).entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<?, ?> entry = it.next();
                out.append(pyRepr(entry.getKey())).append(": ").append(pyRepr(entry.getValue()));
                if (it.hasNext()) {
                    out.append(", ");
                }
            }
            return out.append('}').toString();
        }
        if (value instanceof Collection) {
            StringBuilder out = new StringBuilder("[");
            Iterator<?> it = ((Collection<?>) value).iterator();
            while (it.hasNext()) {
                out.append(pyRepr(it.next()));
                if (it.hasNext()) {
                    out.append(", ");
                }
            }
            return out.append(']').toString();
        }
        return Objects.toString(value);
    }

    private static String reprString(String text) {
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder out = new StringBuilder().append(quote);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == quote || c == '\\') {
                out.append('\\').append(c);
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c == '\t') {
                out.append("\\t");
            } else if (c < 0x20 || c == 0x7f) {
                out.append(String.format(Locale.ROOT, "\\x%02x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.append(quote).toString();
    }
}
