/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Port of manager_server/infrastructure/http_relay.py.
 *
 * <p>HTTP forwarding for the Manager API and its optional local Web server. The upstream client never uses
 * a proxy from the environment ({@code trust_env=False}) and speaks HTTP/1.1.
 *
 * @since 2026-12-18
 */
@Component
public class HttpRelay {
    private static final Logger LOG = LoggerFactory.getLogger(HttpRelay.class);

    /** Default upstream timeout in seconds (Python {@code timeout: float = 30.0}). */
    public static final double DEFAULT_TIMEOUT = 30.0;

    private static final Set<String> HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade");

    private static final String WEB_SURFACE_HEADER = "x-jiuwen-web-surface";

    // java.net.http rejects these request headers; httpx sets them itself as well.
    private static final Set<String> CLIENT_MANAGED = Set.of("expect", "date", "via", "warning", "from");

    private static final String UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~";

    private final HttpClient noRedirectClient;

    private final HttpClient followRedirectClient;

    /**
     * Creates the relay with two shared HTTP clients (redirects off / on).
     */
    public HttpRelay() {
        this.noRedirectClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.followRedirectClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    private static Set<String> hopHeaders(Map<String, List<String>> headers) {
        Set<String> out = new HashSet<>(HOP_HEADERS);
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (!"connection".equalsIgnoreCase(e.getKey())) {
                continue;
            }
            for (String value : e.getValue()) {
                for (String name : value.split(",", -1)) {
                    out.add(name.strip().toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    /**
     * Returns the still percent-encoded path tail after {@code prefix}, falling back to quoting the decoded
     * tail (Python {@code quote(decoded, safe="/")}).
     *
     * @param request incoming request
     * @param prefix raw path prefix, e.g. {@code /idp/v1/}
     * @param decoded the decoded tail captured by the route
     * @return the encoded tail
     */
    public static String encodedTail(HttpServletRequest request, String prefix, String decoded) {
        String raw = request.getRequestURI();
        if (raw != null && raw.startsWith(prefix)) {
            return raw.substring(prefix.length());
        }
        return quote(decoded);
    }

    /**
     * Python {@code urllib.parse.quote(value, safe="/")} (UTF-8).
     *
     * @param value text to quote
     * @return the percent-encoded text
     */
    public static String quote(String value) {
        StringBuilder sb = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c == '/' || (c < 128 && UNRESERVED.indexOf(c) >= 0)) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return sb.toString();
    }

    /**
     * Relays with the defaults (30 s timeout, no redirects, no identity rewriting).
     *
     * @param request incoming request
     * @param upstreamUrl upstream URL (without query)
     * @param tag tag used in logs and in the 502 body
     * @return the upstream response, or 502 {@code "<tag> relay failed"}
     */
    public ResponseEntity<byte[]> relay(HttpServletRequest request, String upstreamUrl, String tag) {
        return relay(request, upstreamUrl, tag, DEFAULT_TIMEOUT, false, null);
    }

    /**
     * Forwards the request to {@code upstreamUrl}, copying method, query string, body and end-to-end headers.
     *
     * <p>When {@code identityBase} is given, the request carries {@code x-jiuwen-web-surface: manager} and a
     * {@code Location} header pointing into {@code identityBase} is rewritten to {@code /idp}.
     *
     * @param request incoming request
     * @param upstreamUrl upstream URL (without query)
     * @param tag tag used in logs and in the 502 body
     * @param timeout timeout in seconds
     * @param followRedirects whether to follow upstream redirects
     * @param identityBase Identity Center base URL, or {@code null}
     * @return the upstream response, or 502 {@code "<tag> relay failed"}
     */
    public ResponseEntity<byte[]> relay(HttpServletRequest request, String upstreamUrl, String tag, double timeout,
            boolean followRedirects, String identityBase) {
        Map<String, List<String>> inbound = requestHeaders(request);
        Set<String> skip = hopHeaders(inbound);
        skip.add("host");
        skip.add("content-length");
        skip.add(WEB_SURFACE_HEADER);
        skip.addAll(CLIENT_MANAGED);
        HttpResponse<byte[]> upstream;
        try {
            byte[] body = request.getInputStream().readAllBytes();
            HttpRequest.Builder builder = HttpRequest.newBuilder(buildUri(upstreamUrl, request.getQueryString()))
                    .timeout(Duration.ofMillis((long) (timeout * 1000)))
                    .method(request.getMethod(), body.length == 0
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            for (Map.Entry<String, List<String>> e : inbound.entrySet()) {
                if (skip.contains(e.getKey())) {
                    continue;
                }
                for (String value : e.getValue()) {
                    builder.header(e.getKey(), value);
                }
            }
            if (identityBase != null) {
                builder.header(WEB_SURFACE_HEADER, "manager");
            }
            HttpClient client = followRedirects ? followRedirectClient : noRedirectClient;
            upstream = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException | IllegalArgumentException ex) {
            LOG.warn("{} upstream unavailable ({})", tag, ex.getClass().getSimpleName());
            return failed(tag);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOG.warn("{} upstream unavailable ({})", tag, ex.getClass().getSimpleName());
            return failed(tag);
        }
        return toResponse(upstream, identityBase, tag);
    }

    private static ResponseEntity<byte[]> failed(String tag) {
        return ResponseEntity.status(502).body((tag + " relay failed").getBytes(StandardCharsets.UTF_8));
    }

    private ResponseEntity<byte[]> toResponse(HttpResponse<byte[]> upstream, String identityBase, String tag) {
        Map<String, List<String>> upstreamHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : upstream.headers().map().entrySet()) {
            if (e.getKey().startsWith(":")) {
                continue;
            }
            upstreamHeaders.computeIfAbsent(e.getKey().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .addAll(e.getValue());
        }
        String encoding = String.join(",", upstreamHeaders.getOrDefault("content-encoding", List.of()))
                .strip().toLowerCase(Locale.ROOT);
        byte[] content = upstream.body() == null ? new byte[0] : upstream.body();
        boolean decoded = true;
        try {
            content = decode(content, encoding);
        } catch (IOException ex) {
            LOG.warn("{} upstream body could not be decoded ({})", tag, ex.getClass().getSimpleName());
            return failed(tag);
        } catch (UnsupportedOperationException ex) {
            // Unknown content coding (e.g. br): pass the body through still encoded.
            decoded = false;
        }
        Set<String> skip = hopHeaders(upstreamHeaders);
        skip.add("content-length");
        if (decoded) {
            skip.add("content-encoding");
        }
        HttpHeaders headers = new HttpHeaders();
        for (Map.Entry<String, List<String>> e : upstreamHeaders.entrySet()) {
            String name = e.getKey();
            if (skip.contains(name)) {
                continue;
            }
            for (String value : e.getValue()) {
                String out = value;
                if (name.equals("location") && identityBase != null && !identityBase.isEmpty()
                        && value.startsWith(identityBase + "/")) {
                    out = "/idp" + value.substring(identityBase.length());
                }
                headers.add(name, out);
            }
        }
        return ResponseEntity.status(upstream.statusCode()).headers(headers).body(content);
    }

    private static byte[] decode(byte[] content, String encoding) throws IOException {
        if (encoding.isEmpty() || encoding.equals("identity") || content.length == 0) {
            return content;
        }
        List<String> codings = new ArrayList<>(List.of(encoding.split(",")));
        Collections.reverse(codings);
        byte[] data = content;
        for (String raw : codings) {
            String coding = raw.strip();
            switch (coding) {
                case "gzip", "x-gzip" -> data = readAll(new GZIPInputStream(new ByteArrayInputStream(data)));
                case "deflate" -> data = inflate(data);
                case "identity", "" -> {
                    // Nothing to decode.
                }
                default -> throw new UnsupportedOperationException(coding);
            }
        }
        return data;
    }

    private static byte[] inflate(byte[] data) throws IOException {
        try {
            return readAll(new InflaterInputStream(new ByteArrayInputStream(data)));
        } catch (ZipException ex) {
            // Some servers send raw deflate without the zlib wrapper (httpx retries the same way).
            return readAll(new InflaterInputStream(new ByteArrayInputStream(data), new Inflater(true)));
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in) {
            return stream.readAllBytes();
        }
    }

    private static URI buildUri(String upstreamUrl, String rawQuery) {
        String base = upstreamUrl;
        int hash = base.indexOf('#');
        if (hash >= 0) {
            base = base.substring(0, hash);
        }
        int q = base.indexOf('?');
        if (q >= 0) {
            base = base.substring(0, q);
        }
        if (rawQuery != null && !rawQuery.isEmpty()) {
            base = base + "?" + rawQuery;
        }
        return URI.create(base);
    }

    private static Map<String, List<String>> requestHeaders(HttpServletRequest request) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            String lower = name.toLowerCase(Locale.ROOT);
            List<String> values = out.computeIfAbsent(lower, k -> new ArrayList<>());
            values.addAll(Collections.list(request.getHeaders(name)));
        }
        return out;
    }
}
