/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.managerconfigpush;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.core.template.A2aDiscovery;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.security.LinkMtlsClientContext;
import com.openjiuwen.manager.server.security.LinkMtlsPeerPin;
import com.openjiuwen.manager.server.security.ManagerLinkMTLSConfig;
import com.openjiuwen.manager.server.security.ManagerLinkTarget;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.PinnedAsyncTransport;

import jakarta.annotation.PreDestroy;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/manager_config_push/client.py.
 *
 * <p>HTTP client for Gateway / Runtime configuration delivery. {@link #httpRequest} is the shared transport
 * layer (endpoint + mTLS + HTTP); {@link #gatewayRequest} / {@link #runtimeRequest} wrap their own response
 * conventions on top of it. Every failure surfaces as {@link IllegalArgumentException} (Python
 * {@code ValueError}).
 *
 * @since 2026-12-18
 */
@Component
public class Client {
    /** Link role of the Gateway ({@code LinkRole = Literal["gateway", "runtime"]}). */
    public static final String ROLE_GATEWAY = "gateway";

    /** Link role of the Agent Runtime. */
    public static final String ROLE_RUNTIME = "runtime";

    /** Default request timeout in seconds of {@code http_request} / {@code gateway_request}. */
    public static final double DEFAULT_TIMEOUT = 30.0;

    private static final Logger LOG = LoggerFactory.getLogger(Client.class);
    /**
     * Mirrors Python {@code json.loads}: trailing data after the document is an error and NaN/Infinity are accepted.
     */
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .build();
    private static final int TEXT_LIMIT = 500;
    private static final String A2A_OUTBOUND_TEMPLATES_PATH = "/api/v1/a2a-outbound-templates";
    private static final List<String> NETWORK_POLICY_FLAGS =
            List.of("allow_http", "allow_private_network", "allow_public_http");

    private final Settings settings;
    private final DevMode devMode;
    private final Db db;
    private final Endpoint endpoint;
    private final ObjectProvider<A2aDiscovery> a2aDiscovery;
    private final ThreadPoolExecutor executor;
    private final Map<Long, HttpClient> clients = new ConcurrentHashMap<>();

    /**
     * Creates the client.
     *
     * @param settings manager settings ({@code agent_runtime_sync_timeout})
     * @param devMode offline development switch
     * @param db default DB handler provider ({@code get_db_handler})
     * @param endpoint instance endpoint resolver
     * @param a2aDiscovery A2A network policy checks (resolved lazily, like the Python local import)
     */
    public Client(Settings settings, DevMode devMode, Db db, Endpoint endpoint,
            ObjectProvider<A2aDiscovery> a2aDiscovery) {
        this.settings = settings;
        this.devMode = devMode;
        this.db = db;
        this.endpoint = endpoint;
        this.a2aDiscovery = a2aDiscovery;
        AtomicInteger ids = new AtomicInteger();
        ThreadFactory threads = runnable -> {
            Thread thread = new Thread(runnable, "manager-config-push-" + ids.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(2, 32, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(1024),
                threads, new ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** Stops the HTTP worker threads. */
    @PreDestroy
    public void close() {
        executor.shutdown();
    }

    // ------------------------------------------------------------------ public API

    /**
     * Sends one synchronous write request to the Gateway Config Receiver with the default 30 s timeout.
     *
     * @param clusterId instance ID
     * @param method HTTP method
     * @param path absolute path such as {@code /api/v1/logging}
     * @param business business JSON fields, or {@code null}
     * @return {@code {"success_flag": true, "result": ..., "transport": "http"}}
     * @throws IllegalArgumentException when the endpoint is missing or the push fails / is rejected
     */
    public Map<String, Object> gatewayRequest(String clusterId, String method, String path,
            Map<String, Object> business) {
        return gatewayRequest(clusterId, method, path, business, DEFAULT_TIMEOUT);
    }

    /**
     * Sends one synchronous write request to the Gateway Config Receiver.
     *
     * @param clusterId instance ID
     * @param method HTTP method
     * @param path absolute path such as {@code /api/v1/logging}
     * @param business business JSON fields, or {@code null}
     * @param timeout timeout in seconds
     * @return {@code {"success_flag": true, "result": ..., "transport": "http"}}
     * @throws IllegalArgumentException when the endpoint is missing or the push fails / is rejected
     */
    public Map<String, Object> gatewayRequest(String clusterId, String method, String path,
            Map<String, Object> business, double timeout) {
        String jid = clusterId == null ? "" : clusterId.strip();
        String gatewayEndpoint = endpoint.requireGatewayEndpoint(jid);
        if (devMode.offlineDevEnabled()) {
            LOG.warn("[LocalOffline] simulated gateway request: {} {} instance={}",
                    method.toUpperCase(Locale.ROOT), path, jid);
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("items", new ArrayList<>());
            inner.put("simulated", true);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success_flag", true);
            out.put("result", inner);
            out.put("transport", "local-offline");
            out.put("simulated", true);
            return out;
        }
        Map<String, Object> payload = business == null ? new LinkedHashMap<>() : new LinkedHashMap<>(business);
        NetworkTarget networkTarget = null;
        if (path.startsWith(A2A_OUTBOUND_TEMPLATES_PATH) && containsCredentialReplace(payload)) {
            networkTarget = validateA2aCredentialTarget(gatewayEndpoint, payload);
        }

        Response resp = httpRequest(jid, ROLE_GATEWAY, method, path, payload,
                new PushOptions(gatewayEndpoint, timeout, null, networkTarget));

        Object result = null;
        Optional<Object> data = resp.json();
        if (data.isPresent() && data.get() instanceof Map<?, ?> dataMap) {
            Object inner = dataMap.get("data");
            if (inner instanceof Map<?, ?> innerMap && innerMap.containsKey("result")) {
                result = innerMap.get("result");
            } else {
                result = inner;
            }
        }

        LOG.info("[ManagerConfigPush] ok cluster_id={} {} {}", jid, method.toUpperCase(Locale.ROOT), path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success_flag", true);
        out.put("result", result);
        out.put("transport", "http");
        return out;
    }

    /**
     * {@code runtime_request} with the settings timeout and the default DB handler.
     *
     * @param clusterId instance ID
     * @param method HTTP method
     * @param path absolute path such as {@code /api/session/config_sync}
     * @param payload JSON payload, or {@code null}
     * @return the Runtime response object, or {@code {"ok": true}}
     * @throws IllegalArgumentException when there is no {@code runtime_host}, the push fails or the Runtime
     *     answers {@code ok=false}
     */
    public Map<String, Object> runtimeRequest(String clusterId, String method, String path,
            Map<String, Object> payload) {
        return runtimeRequest(clusterId, method, path, payload, null, null);
    }

    /**
     * {@code runtime_request} with the settings timeout.
     *
     * @param clusterId instance ID
     * @param method HTTP method
     * @param path absolute path such as {@code /api/session/config_sync}
     * @param payload JSON payload, or {@code null}
     * @param handler DB handler for the mTLS binding lookup, or {@code null}
     * @return the Runtime response object, or {@code {"ok": true}}
     * @throws IllegalArgumentException when there is no {@code runtime_host}, the push fails or the Runtime
     *     answers {@code ok=false}
     */
    public Map<String, Object> runtimeRequest(String clusterId, String method, String path,
            Map<String, Object> payload, DbHandler handler) {
        return runtimeRequest(clusterId, method, path, payload, null, handler);
    }

    /**
     * Sends one synchronous write request to the Agent Runtime. Throws when the instance has no
     * {@code runtime_host} (symmetric to {@link #gatewayRequest}).
     *
     * @param clusterId instance ID
     * @param method HTTP method
     * @param path absolute path such as {@code /api/session/config_sync}
     * @param payload JSON payload, or {@code null}
     * @param timeout timeout in seconds, or {@code null} for {@code AGENT_RUNTIME_SYNC_TIMEOUT}
     * @param handler DB handler for the mTLS binding lookup, or {@code null}
     * @return the Runtime response object, or {@code {"ok": true}}
     * @throws IllegalArgumentException when there is no {@code runtime_host}, the push fails or the Runtime
     *     answers {@code ok=false}
     */
    public Map<String, Object> runtimeRequest(String clusterId, String method, String path,
            Map<String, Object> payload, Double timeout, DbHandler handler) {
        String jid = clusterId == null ? "" : clusterId.strip();
        String runtimeEndpoint = endpoint.requireRuntimeEndpoint(jid);
        if (devMode.offlineDevEnabled()) {
            LOG.warn("[LocalOffline] simulated runtime request: {} {} instance={}",
                    method.toUpperCase(Locale.ROOT), path, jid);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("simulated", true);
            out.put("transport", "local-offline");
            return out;
        }
        double effectiveTimeout = timeout == null ? settings.agentRuntimeSyncTimeout() : timeout;
        Response resp = httpRequest(jid, ROLE_RUNTIME, method, path, payload,
                new PushOptions(runtimeEndpoint, effectiveTimeout, handler, null));
        Object body = resp.json().orElse(null);
        if (body instanceof Map<?, ?> bodyMap && Boolean.FALSE.equals(bodyMap.get("ok"))) {
            Object message = bodyMap.get("error_message");
            throw new IllegalArgumentException(
                    truthy(message) ? String.valueOf(message) : "agent runtime request failed");
        }
        LOG.info("[ManagerConfigPush] runtime ok cluster_id={} {} {}", jid, method.toUpperCase(Locale.ROOT), path);
        if (body instanceof Map<?, ?> bodyMap) {
            Map<String, Object> out = new LinkedHashMap<>();
            bodyMap.forEach((key, value) -> out.put(String.valueOf(key), value));
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        return out;
    }

    /**
     * {@code http_request} with the default timeout, the default DB handler and no network pin.
     *
     * @param clusterId instance ID
     * @param role {@link #ROLE_GATEWAY} or {@link #ROLE_RUNTIME}
     * @param method HTTP method
     * @param path absolute path
     * @param jsonBody JSON body, or {@code null} (sent as {@code {}})
     * @param endpoint base URL resolved by the caller ({@code gateway_host} / {@code runtime_host})
     * @return the raw response (status below 400)
     * @throws IllegalArgumentException on invalid input, transport failure or a rejected request
     */
    public Response httpRequest(String clusterId, String role, String method, String path,
            Map<String, Object> jsonBody, String endpoint) {
        return httpRequest(clusterId, role, method, path, jsonBody,
                new PushOptions(endpoint, DEFAULT_TIMEOUT, null, null));
    }

    /**
     * Shared Manager to Gateway/Runtime HTTP request. {@code options.endpoint} is resolved by the caller; this
     * method attaches mTLS and sends {@code method path}. Business response parsing is left to
     * {@link #gatewayRequest} / {@link #runtimeRequest}.
     *
     * @param clusterId instance ID
     * @param role {@link #ROLE_GATEWAY} or {@link #ROLE_RUNTIME}
     * @param method HTTP method
     * @param path absolute path
     * @param jsonBody JSON body, or {@code null} (sent as {@code {}})
     * @param options endpoint, timeout, DB handler and optional DNS pin
     * @return the raw response (status below 400)
     * @throws IllegalArgumentException on invalid input, transport failure or a rejected request
     */
    public Response httpRequest(String clusterId, String role, String method, String path,
            Map<String, Object> jsonBody, PushOptions options) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("path must start with /: " + pyRepr(path));
        }
        String base = Endpoint.stripTrailingSlashes(options.endpoint() == null ? "" : options.endpoint().strip());
        if (base.isEmpty()) {
            throw new IllegalArgumentException(role + " endpoint is required");
        }

        ManagerLinkMTLSConfig linkMtls = linkMtlsConfig();
        DbHandler handler = options.handler();
        if (handler == null && linkMtls.enforced()) {
            handler = db.getDbHandler();
        }
        ManagerLinkTarget linkTarget = linkMtls.target(handler, jid, role, base);
        String url = linkTarget.endpoint() + path;
        Map<String, String> headers = linkTarget.headers();
        Map<String, Object> payload = jsonBody == null ? new LinkedHashMap<>() : new LinkedHashMap<>(jsonBody);
        String upper = method.toUpperCase(Locale.ROOT);
        Duration timeout = toDuration(options.timeout());

        Response resp;
        try {
            byte[] body = MAPPER.writeValueAsBytes(payload);
            Object transport = linkTarget.clientKwargs().get("transport");
            if (options.networkTarget() == null) {
                resp = sendViaHttpClient(transport, upper, url, headers, body, timeout);
            } else {
                // Python builds _pinned_request on the mTLS-configured client: the DNS pin applies in every link
                // mode, and in enforce mode the pinned connection is additionally authenticated by the binding pin.
                Object peerPin = linkTarget.clientKwargs().get(LinkMtlsPeerPin.CLIENT_KWARG);
                resp = sendPinned(new PinnedExchange(upper, url, options.networkTarget(),
                        peerPin instanceof LinkMtlsPeerPin pin ? pin : null), headers, body, timeout);
            }
        } catch (IOException | RuntimeException exc) {
            // Mirrors Python `except Exception`: every transport-level failure becomes a ValueError.
            throw pushFailed(role, jid, url, exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw pushFailed(role, jid, url, exc);
        }

        if (resp.statusCode() >= 400) {
            String detail = rejectDetail(resp);
            // Validation 4xx: pass through the readable text extracted by rejectDetail instead of wrapping
            // "HTTP push rejected ... detail='{whole JSON}'" (drops transport noise, issue #200). A 422 list
            // detail is turned into loc+msg items by rejectDetail; only 5xx keeps the status wrapper so an
            // unavailable upstream is not reported as a validation error.
            if (resp.statusCode() < 500 && !detail.isEmpty()) {
                throw new IllegalArgumentException(detail);
            }
            throw new IllegalArgumentException(role + " HTTP push rejected status=" + resp.statusCode()
                    + " detail=" + pyRepr(detail));
        }
        return resp;
    }

    // ------------------------------------------------------------------ response helpers

    /**
     * Extracts a readable reason from a Gateway/Runtime error response.
     *
     * <p>The Runtime failure envelope uses {@code error_message} (not FastAPI's {@code detail}); a Gateway 422
     * {@code detail} is a list (Pydantic validation items) from which loc+msg are extracted one by one. Envelope
     * fields are read first so the whole JSON text is not thrown at the caller's toast. In the long run the
     * downstream services should return stable error codes that are passed through directly; until that
     * protocol lands, the loc+msg parsing stays as the compatibility path.
     *
     * @param resp error response
     * @return readable reason, possibly empty
     */
    static String rejectDetail(Response resp) {
        String text = truncate(resp.text() == null ? "" : resp.text(), TEXT_LIMIT);
        Optional<Object> parsed = resp.json();
        if (parsed.isEmpty() || !(parsed.get() instanceof Map<?, ?> body)) {
            return text;
        }
        Object message = body.get("error_message");
        if (message instanceof String str && !str.strip().isEmpty()) {
            return str.strip();
        }
        Object detail = body.get("detail");
        if (detail instanceof String str && !str.strip().isEmpty()) {
            return str.strip();
        }
        if (detail instanceof Map<?, ?> detailMap) {
            for (String key : List.of("message", "error_message", "msg")) {
                Object value = detailMap.get(key);
                if (value instanceof String str && !str.strip().isEmpty()) {
                    return str.strip();
                }
            }
        }
        if (detail instanceof List<?> items) {
            // A FastAPI / Pydantic 422 detail looks like
            // [{"type": "int_parsing", "loc": ["body", "priority"], "msg": "..."}]. Join loc + msg per item into a
            // readable text instead of throwing the whole raw JSON at the caller's toast (issue #200).
            List<String> parts = new ArrayList<>();
            for (Object item : items) {
                if (item instanceof String str) {
                    // The Python loop reuses the outer `text` variable here; keep that so the fallback below
                    // returns the same value.
                    text = str.strip();
                    if (!text.isEmpty()) {
                        parts.add(text);
                    }
                    continue;
                }
                if (item instanceof Map<?, ?> itemMap) {
                    Object msg = itemMap.get("msg");
                    if (!(msg instanceof String msgText) || msgText.strip().isEmpty()) {
                        continue;
                    }
                    Object loc = itemMap.get("loc");
                    if (loc instanceof List<?> locParts && !locParts.isEmpty()) {
                        List<String> locTexts = new ArrayList<>();
                        for (Object part : locParts) {
                            if (!"".equals(part)) {
                                locTexts.add(pyStr(part));
                            }
                        }
                        String locText = String.join(".", locTexts);
                        if (!locText.isEmpty()) {
                            parts.add(locText + ": " + msgText.strip());
                            continue;
                        }
                    }
                    parts.add(msgText.strip());
                }
            }
            if (!parts.isEmpty()) {
                return String.join("; ", parts);
            }
        }
        return text;
    }

    /**
     * Whether a JSON value contains a credential {@code {"operation": "replace", "value": ...}} instruction.
     *
     * @param value JSON value
     * @return true when any nested object is a credential replacement
     */
    static boolean containsCredentialReplace(Object value) {
        if (value instanceof Map<?, ?> map) {
            if ("replace".equals(map.get("operation")) && map.containsKey("value")) {
                return true;
            }
            for (Object item : map.values()) {
                if (containsCredentialReplace(item)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (containsCredentialReplace(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    private NetworkTarget validateA2aCredentialTarget(String gatewayEndpoint, Map<String, Object> payload) {
        Object rawData = payload.get("data");
        Object data = truthy(rawData) ? rawData : Map.of();
        Object rawPolicy = data instanceof Map<?, ?> dataMap ? dataMap.get("network_policy") : null;
        Map<?, ?> policy = rawPolicy instanceof Map<?, ?> policyMap ? policyMap : Map.of();
        Map<String, Boolean> flags = new LinkedHashMap<>();
        for (String name : NETWORK_POLICY_FLAGS) {
            flags.put(name, Boolean.TRUE.equals(policy.get(name)));
        }
        A2aDiscovery.normalizeUrl(gatewayEndpoint, null);
        Map.Entry<String, String> target;
        try {
            target = a2aDiscovery.getObject().validateTarget(gatewayEndpoint, flags.get("allow_http"),
                    flags.get("allow_private_network"), flags.get("allow_public_http"));
        } catch (IllegalArgumentException exc) {
            throw new IllegalArgumentException(
                    "A2A credential sync blocked by network access settings: " + exc.getMessage(), exc);
        }
        return new NetworkTarget(target.getKey(), target.getValue());
    }

    // ------------------------------------------------------------------ transport

    private Response sendViaHttpClient(Object transport, String method, String url, Map<String, String> headers,
            byte[] body, Duration timeout) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Accept", "*/*")
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(builder::header);
        HttpRequest request = builder.build();
        HttpResponse<byte[]> response;
        if (transport instanceof PinnedAsyncTransport pinned) {
            response = pinned.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } else {
            response = httpClient(timeout).send(request, HttpResponse.BodyHandlers.ofByteArray());
        }
        return new Response(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
    }

    private HttpClient httpClient(Duration timeout) {
        return clients.computeIfAbsent(timeout.toMillis(), millis -> HttpClient.newBuilder()
                .connectTimeout(timeout)
                .sslContext(tlsContext())
                .sslParameters(LinkMtlsClientContext.clientParameters())
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(executor)
                .build());
    }

    /**
     * Port of the {@code _pinned_request} branch: connects to the validated address while keeping the original
     * host for SNI, TLS hostname verification and the {@code Host} header (DNS-rebinding protection). In link mTLS
     * enforce mode the TLS session is opened with the binding's pinned profile context and the peer certificate is
     * checked against the binding fingerprint before the request is written (Python {@code PinnedAsyncTransport}).
     */
    private Response sendPinned(PinnedExchange pinned, Map<String, String> headers, byte[] body, Duration timeout)
            throws IOException {
        URI uri = URI.create(pinned.url());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean https = "https".equals(scheme);
        LinkMtlsPeerPin peerPin = pinned.peerPin();
        if (peerPin != null) {
            peerPin.recheck();
            if (!https) {
                throw new LinkProfileError("pinned transport refuses plaintext HTTP");
            }
        }
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        String requestTarget = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        int millis = (int) Math.min(Integer.MAX_VALUE, timeout.toMillis());
        Map<String, String> requestHeaders = new LinkedHashMap<>();
        requestHeaders.put("Host", uri.getRawAuthority());
        requestHeaders.put("Accept", "*/*");
        requestHeaders.put("Content-Type", "application/json");
        requestHeaders.put("Content-Length", String.valueOf(body.length));
        requestHeaders.put("Connection", "close");
        requestHeaders.putAll(headers);
        NetworkTarget target = pinned.target();
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(target.address(), port), millis);
            plain.setSoTimeout(millis);
            if (!https) {
                return exchange(plain, pinned.method(), requestTarget, requestHeaders, body);
            }
            try (SSLSocket socket = peerPin != null ? peerPin.handshake(plain, target.host(), port)
                    : wrapTls(plain, target.host(), port)) {
                Response response = exchange(socket, pinned.method(), requestTarget, requestHeaders, body);
                if (peerPin != null) {
                    // Python _ProfileStream re-checks the profile while the body is received.
                    peerPin.recheck();
                }
                return response;
            }
        }
    }

    private SSLSocket wrapTls(Socket plain, String host, int port) throws IOException {
        SSLSocket socket = (SSLSocket) tlsContext().getSocketFactory().createSocket(plain, host, port, true);
        // TLS 1.2+ and host name verification against the original host (httpx default verify context).
        SSLParameters parameters = LinkMtlsClientContext.clientParameters();
        if (!isIpLiteral(host)) {
            parameters.setServerNames(List.of(new SNIHostName(host)));
        }
        socket.setSSLParameters(parameters);
        socket.startHandshake();
        return socket;
    }

    /**
     * Link mTLS configuration of one request (Python {@code ManagerLinkMTLSConfig.from_env()}, read per request).
     * Overridable for tests.
     *
     * @return link configuration
     */
    protected ManagerLinkMTLSConfig linkMtlsConfig() {
        return ManagerLinkMTLSConfig.fromEnv();
    }

    /**
     * Trust material of requests outside link mTLS enforce mode (Python {@code httpx.AsyncClient(verify=True)}): the
     * JVM default context. Overridable for tests, which inject a custom trust store like Python's {@code verify=}.
     * Must return the same context on every call (HTTP clients are cached per timeout).
     *
     * @return TLS context
     * @throws IllegalStateException when the JVM has no default TLS context
     */
    protected SSLContext tlsContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException exc) {
            LOG.warn("default TLS context is unavailable for the manager config push", exc);
            throw new IllegalStateException("default TLS context is unavailable", exc);
        }
    }

    private static Response exchange(Socket socket, String method, String requestTarget,
            Map<String, String> headers, byte[] body) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(requestTarget).append(" HTTP/1.1\r\n");
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (hasLineBreak(header.getKey()) || hasLineBreak(header.getValue())) {
                throw new IOException("Illegal header name or value: " + header.getKey());
            }
            head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        }
        head.append("\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
        return readResponse(new BufferedInputStream(socket.getInputStream()), method);
    }

    private static Response readResponse(InputStream in, String method) throws IOException {
        int status;
        Map<String, String> headers;
        do {
            String statusLine = readLine(in);
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
                throw new IOException("malformed HTTP status line");
            }
            try {
                status = Integer.parseInt(parts[1]);
            } catch (NumberFormatException exc) {
                throw new IOException("malformed HTTP status code", exc);
            }
            headers = new LinkedHashMap<>();
            for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).strip());
                }
            }
        } while (status >= 100 && status < 200);
        byte[] content;
        if ("HEAD".equals(method) || status == 204 || status == 304) {
            content = new byte[0];
        } else if ("chunked".equalsIgnoreCase(headers.getOrDefault("transfer-encoding", ""))) {
            content = readChunked(in);
        } else if (headers.containsKey("content-length")) {
            int length;
            try {
                length = Integer.parseInt(headers.get("content-length"));
            } catch (NumberFormatException exc) {
                throw new IOException("malformed Content-Length", exc);
            }
            content = in.readNBytes(length);
        } else {
            content = in.readAllBytes();
        }
        return new Response(status, new String(content, StandardCharsets.UTF_8));
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            int semi = sizeLine.indexOf(';');
            String sizeText = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).strip();
            int size;
            try {
                size = Integer.parseInt(sizeText, 16);
            } catch (NumberFormatException exc) {
                throw new IOException("malformed chunk size", exc);
            }
            if (size == 0) {
                for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
                    LOG.debug("ignoring HTTP trailer line of {} chars", line.length());
                }
                return out.toByteArray();
            }
            out.write(in.readNBytes(size));
            readLine(in);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int value = in.read();
        while (value != '\n') {
            if (value < 0) {
                throw new IOException("connection closed while reading the HTTP response");
            }
            if (value != '\r') {
                line.write(value);
            }
            value = in.read();
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    // ------------------------------------------------------------------ small helpers

    private static IllegalArgumentException pushFailed(String role, String jid, String url, Exception exc) {
        String message = exc.getMessage() == null ? "" : exc.getMessage();
        return new IllegalArgumentException(
                role + " HTTP push failed cluster_id=" + pyRepr(jid) + " url=" + url + ": " + message, exc);
    }

    private static Duration toDuration(double seconds) {
        return Duration.ofMillis(Math.max(1L, Math.round(seconds * 1000.0)));
    }

    private static boolean hasLineBreak(String text) {
        return text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || !octet.chars().allMatch(Character::isDigit)) {
                return false;
            }
        }
        return true;
    }

    /** Python {@code text[:limit]} counted in code points. */
    private static String truncate(String text, int limit) {
        if (text.codePointCount(0, text.length()) <= limit) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }

    /** Python truthiness of a JSON value. */
    private static boolean truthy(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return false;
        }
        if (value instanceof String str) {
            return !str.isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0;
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }

    /** Python {@code str()} of a JSON scalar. */
    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean bool) {
            return bool ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /**
     * Python {@code repr(str)}.
     *
     * @param text text, may be {@code null}
     * @return quoted text ({@code None} for null)
     */
    static String pyRepr(String text) {
        if (text == null) {
            return "None";
        }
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

    // ------------------------------------------------------------------ value types

    /**
     * Port of manager_server/manager_config_push/client.py ({@code http_request} keyword options).
     *
     * @param endpoint base URL resolved by the caller
     * @param timeout timeout in seconds
     * @param handler DB handler for the mTLS binding lookup, or {@code null}
     * @param networkTarget validated DNS pin, or {@code null}
     */
    public record PushOptions(String endpoint, double timeout, DbHandler handler, NetworkTarget networkTarget) {
    }

    /**
     * Port of manager_server/manager_config_push/client.py ({@code network_target}: the
     * {@code (host, address)} tuple returned by {@code a2a_discovery._validate_target}).
     *
     * @param host lower-case logical host name used for SNI and certificate verification
     * @param address resolved IP address to connect to
     */
    public record NetworkTarget(String host, String address) {
    }

    /** One DNS-pinned request: method, logical URL, validated address and the optional link mTLS peer pin. */
    private record PinnedExchange(String method, String url, NetworkTarget target, LinkMtlsPeerPin peerPin) {
    }

    /**
     * Port of manager_server/manager_config_push/client.py (the {@code httpx.Response} returned by
     * {@code http_request}).
     *
     * @param statusCode HTTP status
     * @param text decoded body text
     */
    public record Response(int statusCode, String text) {
        /**
         * Python {@code resp.json()}; empty when the body is not valid JSON or is JSON {@code null}.
         *
         * @return parsed JSON value
         */
        public Optional<Object> json() {
            if (text == null) {
                return Optional.empty();
            }
            try {
                return Optional.ofNullable(MAPPER.readValue(text, Object.class));
            } catch (JsonProcessingException exc) {
                LOG.debug("push response body is not JSON: {}", exc.getOriginalMessage());
                return Optional.empty();
            }
        }
    }
}
