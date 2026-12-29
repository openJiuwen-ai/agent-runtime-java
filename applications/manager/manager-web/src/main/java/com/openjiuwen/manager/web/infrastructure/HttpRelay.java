/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web.infrastructure;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Port of manager_server/infrastructure/http_relay.py: HTTP forwarding for the Manager API and
 * its optional local Web server.
 *
 * <p>Copied into the manager-web module so that it does not depend on manager-server. Like the
 * Python version the relay buffers the request body and the upstream response (httpx
 * {@code client.request(...)} followed by {@code upstream.content}); it does not stream.
 *
 * @since 2026-12-18
 */
@Component
public class HttpRelay {
    /** Hop-by-hop headers never forwarded in either direction ({@code _HOP_HEADERS}). */
    public static final Set<String> HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade");

    /** Header the relay owns: always stripped from the inbound request. */
    public static final String WEB_SURFACE_HEADER = "x-jiuwen-web-surface";

    private static final Logger LOG = LoggerFactory.getLogger(HttpRelay.class);

    /**
     * Request headers that {@code java.net.http} refuses to set (it throws
     * {@code IllegalArgumentException}); httpx would forward {@code expect}, the others are
     * already dropped by the Python skip list.
     */
    private static final Set<String> CLIENT_RESTRICTED_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade");

    private final ConcurrentMap<String, HttpClient> clients = new ConcurrentHashMap<>();

    /**
     * Port of {@code _hop_headers(headers)}: the static hop-by-hop set plus every header named in
     * the message's {@code Connection} header.
     *
     * @param connectionHeader value of the {@code Connection} header, empty when absent
     * @return lower-case header names that must not be forwarded
     */
    public static Set<String> hopHeaders(String connectionHeader) {
        Set<String> names = new HashSet<>(HOP_HEADERS);
        for (String name : connectionHeader.split(",", -1)) {
            names.add(name.strip().toLowerCase(Locale.ROOT));
        }
        return names;
    }

    /**
     * Port of {@code encoded_tail(request, prefix, decoded)}: the still-percent-encoded part of
     * the request path after {@code prefix}, so identifiers containing encoded characters reach
     * the upstream unchanged.
     *
     * @param request inbound request
     * @param prefix raw path prefix, e.g. {@code /idp/}
     * @param decoded decoded tail captured by the route
     * @return the encoded tail
     */
    public static String encodedTail(HttpServletRequest request, String prefix, String decoded) {
        return encodedTail(rawPath(request), prefix, decoded);
    }

    /**
     * Same as {@link #encodedTail(HttpServletRequest, String, String)} on a raw path string.
     *
     * @param rawPath raw (undecoded) request path without query string
     * @param prefix raw path prefix
     * @param decoded decoded tail captured by the route
     * @return the encoded tail
     */
    public static String encodedTail(String rawPath, String prefix, String decoded) {
        if (rawPath.startsWith(prefix)) {
            return rawPath.substring(prefix.length());
        }
        return UrlQuoting.quote(decoded, "/");
    }

    /**
     * Returns the raw request path (ASGI {@code raw_path}): the undecoded request URI without the
     * servlet context path and without the query string.
     *
     * @param request inbound request
     * @return raw path starting with {@code /}
     */
    public static String rawPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    /**
     * Port of {@code relay(request, upstream_url, tag, *, timeout, follow_redirects, identity_base)}.
     *
     * <p>Forwards method, query string, body and all non hop-by-hop headers (minus {@code host},
     * {@code content-length} and {@code x-jiuwen-web-surface}) to {@code upstreamUrl}. Transport
     * failures become {@code 502 "<tag> relay failed"}; any upstream status is passed through.
     *
     * @param request inbound request
     * @param upstreamUrl upstream URL without query string
     * @param tag label used in logs and in the 502 body
     * @param options timeout, redirect and identity-base options
     * @return the buffered upstream response
     * @throws IOException when the inbound request body cannot be read
     */
    public RelayResponse relay(HttpServletRequest request, String upstreamUrl, String tag, RelayOptions options)
            throws IOException {
        byte[] body = request.getInputStream().readAllBytes();
        HttpRequest.Builder builder = HttpRequest.newBuilder(upstreamUri(upstreamUrl, request.getQueryString()))
                .timeout(options.timeout())
                .method(request.getMethod(), body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        for (Map.Entry<String, String> header : outboundHeaders(request, options)) {
            builder.header(header.getKey(), header.getValue());
        }
        HttpResponse<byte[]> upstream;
        Optional<byte[]> decoded;
        try {
            upstream = client(options).send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            decoded = decodeContent(upstream.headers(), upstream.body());
        } catch (IOException exc) {
            return relayFailed(tag, exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            return relayFailed(tag, exc);
        }
        return new RelayResponse(upstream.statusCode(), inboundHeaders(upstream.headers(), options,
                decoded.isPresent()), decoded.orElse(upstream.body()));
    }

    /**
     * Builds the outbound header list of the relay.
     *
     * @param request inbound request
     * @param options relay options
     * @return header name/value pairs (lower-case names), duplicates kept
     */
    static List<Map.Entry<String, String>> outboundHeaders(HttpServletRequest request, RelayOptions options) {
        String connection = Optional.ofNullable(request.getHeader("connection")).orElse("");
        Set<String> skip = hopHeaders(connection);
        skip.add("host");
        skip.add("content-length");
        skip.add(WEB_SURFACE_HEADER);
        List<Map.Entry<String, String>> outbound = new ArrayList<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (skip.contains(lower) || CLIENT_RESTRICTED_HEADERS.contains(lower)) {
                continue;
            }
            for (String value : Collections.list(request.getHeaders(name))) {
                outbound.add(new AbstractMap.SimpleImmutableEntry<>(lower, value));
            }
        }
        if (options.identityBase().isPresent()) {
            outbound.add(new AbstractMap.SimpleImmutableEntry<>(WEB_SURFACE_HEADER, "manager"));
        }
        return outbound;
    }

    private static URI upstreamUri(String upstreamUrl, String queryString) {
        // httpx: URL(upstream_url).copy_with(query=request.scope["query_string"] or None)
        if (queryString == null || queryString.isEmpty()) {
            return URI.create(upstreamUrl);
        }
        return URI.create(upstreamUrl + "?" + queryString);
    }

    private static List<Map.Entry<String, String>> inboundHeaders(HttpHeaders upstreamHeaders, RelayOptions options,
            boolean isDecoded) {
        Set<String> skip = hopHeaders(upstreamHeaders.firstValue("connection").orElse(""));
        skip.add("content-length");
        if (isDecoded) {
            // The body was decoded like httpx does, so the encoding header no longer applies.
            skip.add("content-encoding");
        }
        String identityBase = options.identityBase().orElse("");
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : upstreamHeaders.map().entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (skip.contains(name) || name.startsWith(":")) {
                continue;
            }
            for (String value : entry.getValue()) {
                String forwarded = value;
                if ("location".equals(name) && !identityBase.isEmpty() && value.startsWith(identityBase + "/")) {
                    forwarded = "/idp" + value.substring(identityBase.length());
                }
                headers.add(new AbstractMap.SimpleImmutableEntry<>(name, forwarded));
            }
        }
        return headers;
    }

    /**
     * Decodes the body according to {@code Content-Encoding} like httpx's {@code response.content}
     * (gzip and deflate; identity is a no-op).
     *
     * @param headers upstream response headers
     * @param body raw upstream body
     * @return the decoded body, or empty when a coding is unsupported (e.g. br, zstd); the caller
     *     then forwards the raw body and keeps the {@code Content-Encoding} header
     * @throws IOException when compressed data is corrupt (httpx raises {@code DecodingError})
     */
    static Optional<byte[]> decodeContent(HttpHeaders headers, byte[] body) throws IOException {
        List<String> codings = new ArrayList<>();
        for (String value : headers.allValues("content-encoding")) {
            for (String coding : value.split(",", -1)) {
                String trimmed = coding.strip().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    codings.add(trimmed);
                }
            }
        }
        if (codings.isEmpty() || body.length == 0) {
            return Optional.of(body);
        }
        byte[] current = body;
        for (int index = codings.size() - 1; index >= 0; index--) {
            Optional<byte[]> decoded = decodeOne(codings.get(index), current);
            if (decoded.isEmpty()) {
                return decoded;
            }
            current = decoded.get();
        }
        return Optional.of(current);
    }

    private static Optional<byte[]> decodeOne(String coding, byte[] data) throws IOException {
        switch (coding) {
            case "identity":
                return Optional.of(data);
            case "gzip":
            case "x-gzip":
                try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
                    return Optional.of(in.readAllBytes());
                }
            case "deflate":
                return Optional.of(inflate(data));
            default:
                return Optional.empty();
        }
    }

    private static byte[] inflate(byte[] data) throws IOException {
        // httpx DeflateDecoder: try zlib-wrapped data first, then fall back to raw deflate.
        try (InputStream in = new InflaterInputStream(new ByteArrayInputStream(data))) {
            return in.readAllBytes();
        } catch (ZipException zlibFailure) {
            LOG.debug("deflate body is not zlib-wrapped, retrying as raw deflate: {}", zlibFailure.getMessage());
            Inflater raw = new Inflater(true);
            try (InputStream in = new InflaterInputStream(new ByteArrayInputStream(data), raw)) {
                return in.readAllBytes();
            } finally {
                raw.end();
            }
        }
    }

    private static RelayResponse relayFailed(String tag, Exception exc) {
        LOG.warn("{} upstream unavailable ({})", tag, exc.getClass().getSimpleName());
        return new RelayResponse(502, List.of(), (tag + " relay failed").getBytes(StandardCharsets.UTF_8));
    }

    private HttpClient client(RelayOptions options) {
        String key = options.timeout().toMillis() + "/" + options.isFollowRedirects();
        return clients.computeIfAbsent(key, ignored -> newClient(options.timeout(), options.isFollowRedirects()));
    }

    /**
     * Creates a client equivalent to {@code httpx.AsyncClient(timeout=..., trust_env=False,
     * follow_redirects=...)}: no proxy from the environment, HTTP/1.1 (no h2c upgrade).
     *
     * @param timeout connect timeout
     * @param isFollowRedirects whether redirects are followed
     * @return a new client
     */
    public static HttpClient newClient(Duration timeout, boolean isFollowRedirects) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .followRedirects(isFollowRedirects ? HttpClient.Redirect.ALWAYS : HttpClient.Redirect.NEVER)
                .build();
    }
}
