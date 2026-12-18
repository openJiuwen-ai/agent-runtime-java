/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * Port of foundation/security/link_transport.py {@code PinnedAsyncTransport}.
 *
 * <p>Enforces pin verification BEFORE sending headers/body. A per-request client intentionally
 * avoids reusing connections across profile revocation/rotation. SSE stays on its connection until
 * completion; every received chunk re-checks the profile. Keep-alive pooling can be added only with
 * equivalent pre-write verification.
 *
 * @since 2026-12-18
 */
public final class PinnedAsyncTransport {
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();
    private static final ThreadFactory THREADS = runnable -> {
        Thread thread = new Thread(runnable, "link-mtls-http-" + THREAD_IDS.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    };
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(2, 32, 60, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1024), THREADS, new ThreadPoolExecutor.CallerRunsPolicy());
    private static final int MAX_HEADER_LINE = 64 * 1024;

    private final LinkProfile profile;
    private final String role;
    private final Set<String> expectedFingerprints;
    private final String caFile;

    /**
     * Creates the transport.
     *
     * @param profile local link profile
     * @param role role the server must authenticate as
     * @param expectedFingerprints instance-binding pins overriding the profile role pins, or {@code null}
     * @param caFile CA bundle override, or {@code null}
     */
    public PinnedAsyncTransport(LinkProfile profile, String role, Set<String> expectedFingerprints, String caFile) {
        this.profile = profile;
        this.role = role;
        this.expectedFingerprints = expectedFingerprints == null ? null : Set.copyOf(expectedFingerprints);
        this.caFile = caFile;
    }

    /**
     * Sends one request on a fresh pinned TLS connection.
     *
     * @param request HTTPS request
     * @param handler body handler; its subscriber re-checks the profile for every chunk
     * @param <T> body type
     * @return response
     * @throws LinkProfileError when the profile is revoked, the URL is plaintext or the peer is not pinned
     * @throws IOException on transport failures (Python {@code httpx.TransportError})
     * @throws InterruptedException when interrupted
     */
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        profile.current();
        if (!"https".equalsIgnoreCase(request.uri().getScheme())) {
            throw new LinkProfileError("pinned transport refuses plaintext HTTP");
        }
        AtomicReference<PinningTrustManager> trust = new AtomicReference<>();
        HttpClient client = HttpClient.newBuilder()
                .sslContext(context(trust))
                .sslParameters(TlsMaterial.clientParameters())
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(EXECUTOR)
                .build();
        HttpResponse<T> response;
        try {
            response = client.send(request, info -> new ProfileStream<>(handler.apply(info), profile));
        } catch (IOException exc) {
            throw reraise(exc);
        }
        if (!trust.get().isChecked()) {
            throw new LinkProfileError("transport did not expose an authenticated TLS peer");
        }
        return response;
    }

    /**
     * Sends one request and exposes the body as a stream re-checked chunk by chunk (SSE).
     *
     * @param request HTTPS request
     * @return streaming response
     * @throws IOException on transport failures
     * @throws InterruptedException when interrupted
     */
    public HttpResponse<InputStream> stream(HttpRequest request) throws IOException, InterruptedException {
        return send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /**
     * HTTP/1.1 exchange that connects to {@code connectHost} while keeping the logical host for SNI,
     * hostname verification and the {@code Host} header (used by the deployment worker to reach a
     * resolved ClusterIP without {@code verify=False} or an HTTPS-to-HTTP downgrade).
     *
     * @param method HTTP method
     * @param logical logical HTTPS URL
     * @param connectHost address to connect to
     * @param headers request headers
     * @param body request body, or {@code null}
     * @param timeout connect/read timeout
     * @return response
     * @throws IOException on transport failures
     */
    RawHttpResponse exchange(String method, URI logical, String connectHost, Map<String, String> headers, byte[] body,
            Duration timeout) throws IOException {
        profile.current();
        if (!"https".equalsIgnoreCase(logical.getScheme())) {
            throw new LinkProfileError("pinned transport refuses plaintext HTTP");
        }
        String host = logical.getHost();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port = logical.getPort() > 0 ? logical.getPort() : 443;
        int millis = (int) Math.min(Integer.MAX_VALUE, timeout.toMillis());
        AtomicReference<PinningTrustManager> trust = new AtomicReference<>();
        SSLContext context = context(trust);
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(connectHost, port), millis);
            plain.setSoTimeout(millis);
            try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true)) {
                SSLParameters parameters = TlsMaterial.clientParameters();
                if (IpAddressText.parse(host).isEmpty()) {
                    parameters.setServerNames(List.of(new SNIHostName(host)));
                }
                socket.setSSLParameters(parameters);
                try {
                    socket.startHandshake();
                } catch (IOException exc) {
                    throw reraise(exc);
                }
                if (!trust.get().isChecked()) {
                    throw new LinkProfileError("transport did not expose an authenticated TLS peer");
                }
                writeRequest(socket.getOutputStream(), method, logical, headers, body);
                return readResponse(new BufferedInputStream(socket.getInputStream()));
            }
        }
    }

    private void writeRequest(OutputStream out, String method, URI logical, Map<String, String> headers, byte[] body)
            throws IOException {
        String target = logical.getRawPath() == null || logical.getRawPath().isEmpty() ? "/" : logical.getRawPath();
        if (logical.getRawQuery() != null) {
            target = target + "?" + logical.getRawQuery();
        }
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
        Map<String, String> all = new LinkedHashMap<>();
        all.put("Host", logical.getRawAuthority());
        all.put("Accept", "*/*");
        all.putAll(headers);
        all.put("Connection", "close");
        if (body != null) {
            all.put("Content-Length", String.valueOf(body.length));
        }
        for (Map.Entry<String, String> entry : all.entrySet()) {
            head.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null) {
            out.write(body);
        }
        out.flush();
    }

    private RawHttpResponse readResponse(InputStream in) throws IOException {
        String status = readLine(in);
        String[] parts = status.split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            throw new IOException("malformed HTTP status line");
        }
        int code;
        try {
            code = Integer.parseInt(parts[1]);
        } catch (NumberFormatException exc) {
            throw new IOException("malformed HTTP status code", exc);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
            }
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if ("chunked".equalsIgnoreCase(headers.getOrDefault("transfer-encoding", ""))) {
            readChunked(in, body);
        } else if (headers.containsKey("content-length")) {
            long remaining;
            try {
                remaining = Long.parseLong(headers.get("content-length"));
            } catch (NumberFormatException exc) {
                throw new IOException("malformed Content-Length", exc);
            }
            copy(in, body, remaining);
        } else {
            copy(in, body, Long.MAX_VALUE);
        }
        return new RawHttpResponse(code, headers, body.toByteArray());
    }

    private void readChunked(InputStream in, ByteArrayOutputStream body) throws IOException {
        while (true) {
            String sizeLine = readLine(in);
            int semicolon = sizeLine.indexOf(';');
            String size = (semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).trim();
            long length;
            try {
                length = Long.parseLong(size, 16);
            } catch (NumberFormatException exc) {
                throw new IOException("malformed chunk size", exc);
            }
            if (length == 0) {
                for (String trailer = readLine(in); !trailer.isEmpty(); trailer = readLine(in)) {
                    // Trailer headers are ignored.
                    continue;
                }
                return;
            }
            copy(in, body, length);
            readLine(in);
        }
    }

    private void copy(InputStream in, ByteArrayOutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[8192];
        long remaining = limit;
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) {
                if (limit != Long.MAX_VALUE) {
                    throw new IOException("connection closed before the response body was complete");
                }
                return;
            }
            profile.current();
            out.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int value = in.read();
            if (value < 0) {
                if (line.length() == 0) {
                    throw new IOException("connection closed while reading the response");
                }
                break;
            }
            if (value == '\n') {
                break;
            }
            if (value != '\r') {
                line.append((char) value);
            }
            if (line.length() > MAX_HEADER_LINE) {
                throw new IOException("response header line too long");
            }
        }
        return line.toString();
    }

    private SSLContext context(AtomicReference<PinningTrustManager> trust) {
        // Same as profile.ssl_context(ca_file=...): built from the current profile generation.
        return profile.sslContext(caFile, delegate -> {
            PinningTrustManager pinning = new PinningTrustManager(delegate, profile, role, expectedFingerprints);
            trust.set(pinning);
            return pinning;
        });
    }

    /**
     * Re-raises a {@link LinkProfileError} carried as a cause of a TLS failure, else returns the I/O error.
     *
     * @param exc transport failure
     * @return the transport failure when no profile error is involved
     */
    static IOException reraise(IOException exc) {
        for (Throwable cause = exc; cause != null; cause = cause.getCause()) {
            if (cause instanceof LinkProfileError) {
                throw (LinkProfileError) cause;
            }
        }
        return exc;
    }
}
