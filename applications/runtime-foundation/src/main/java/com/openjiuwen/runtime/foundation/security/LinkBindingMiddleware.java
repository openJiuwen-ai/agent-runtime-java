/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of foundation/security/link_stream_guard.py {@code LinkBindingMiddleware}.
 *
 * <p>Link authorization for new requests AND in-flight response streams. Authorization is checked
 * before every send and periodically while the application is idle. Revocation cancels the response
 * producer, allowing its finally blocks to run. No polling request, synthetic SSE event or
 * caller-supplied certificate header.
 *
 * <p>The ASGI contract is mirrored with small functional interfaces: a request is a {@code scope}
 * map ({@code type}, {@code path}, {@code headers}) and the application emits message maps
 * ({@code http.response.start} with {@code status}/{@code headers},
 * {@code http.response.body} with {@code body}/{@code more_body}). Servlet or Netty adapters translate
 * to and from this contract. The application runs on the calling thread; cancellation is an
 * interrupt (Python task cancellation) delivered by a named watcher thread, and a revoked
 * {@code send} raises {@link CancellationException} (Python {@code CancelledError}).
 *
 * @since 2026-12-18
 */
public class LinkBindingMiddleware implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LinkBindingMiddleware.class);
    private static final AtomicInteger IDS = new AtomicInteger();

    private final Application app;
    private final Authorizer authorize;
    private final double checkInterval;
    private final ScheduledThreadPoolExecutor watcher;

    /**
     * Creates the middleware with the default check interval of 0.5 seconds.
     *
     * @param app wrapped application
     * @param authorize authorization callback (raises on failure)
     */
    public LinkBindingMiddleware(Application app, Authorizer authorize) {
        this(app, authorize, 0.5);
    }

    /**
     * Creates the middleware.
     *
     * @param app wrapped application
     * @param authorize authorization callback (raises on failure)
     * @param checkInterval idle re-check interval in seconds, positive and finite
     * @throws IllegalArgumentException when the interval is not positive and finite
     */
    public LinkBindingMiddleware(Application app, Authorizer authorize, double checkInterval) {
        if (Double.isNaN(checkInterval) || Double.isInfinite(checkInterval) || checkInterval <= 0) {
            throw new IllegalArgumentException("link authorization interval must be positive and finite");
        }
        this.app = app;
        this.authorize = authorize;
        this.checkInterval = checkInterval;
        int id = IDS.incrementAndGet();
        AtomicInteger threads = new AtomicInteger();
        this.watcher = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "link-binding-watch-" + id + "-" + threads.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        this.watcher.setRemoveOnCancelPolicy(true);
    }

    /**
     * Handles one ASGI-style call.
     *
     * @param scope request scope
     * @param receive request body source (passed through)
     * @param send response sink
     * @throws Exception whatever the application raises when authorization stays valid, or
     *     {@link LinkProfileError} when a fixed-length response is revoked mid-body
     */
    public void call(Map<String, Object> scope, Receive receive, Send send) throws Exception {
        if (!"http".equals(scope.get("type"))) {
            app.call(scope, receive, send);
            return;
        }
        new Exchange(scope, send).run(receive);
    }

    /**
     * Stops the watcher thread.
     */
    @Override
    public void close() {
        watcher.shutdownNow();
    }

    private static Map<String, String> decodeHeaders(Object raw) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (!(raw instanceof List)) {
            return headers;
        }
        for (Object pair : (List<?>) raw) {
            Object key;
            Object value;
            if (pair instanceof Map.Entry) {
                key = ((Map.Entry<?, ?>) pair).getKey();
                value = ((Map.Entry<?, ?>) pair).getValue();
            } else if (pair instanceof List && ((List<?>) pair).size() == 2) {
                key = ((List<?>) pair).get(0);
                value = ((List<?>) pair).get(1);
            } else if (pair instanceof Object[] && ((Object[]) pair).length == 2) {
                key = ((Object[]) pair)[0];
                value = ((Object[]) pair)[1];
            } else {
                continue;
            }
            headers.put(latin1(key), latin1(value));
        }
        return headers;
    }

    private static String latin1(Object value) {
        if (value instanceof byte[]) {
            return new String((byte[]) value, StandardCharsets.ISO_8859_1);
        }
        return String.valueOf(value);
    }

    /** State of one HTTP exchange (the closure variables of the Python {@code __call__}). */
    private final class Exchange {
        private final Map<String, Object> scope;
        private final Send send;
        private final LinkRequest request;
        private final ReentrantLock lock = new ReentrantLock();
        private final ReentrantLock stateLock = new ReentrantLock();
        private volatile String reason;
        private volatile boolean revoked;
        private boolean started;
        private boolean finished;
        private Long contentLength;
        private long sentBytes;
        private Thread appThread;
        private boolean appRunning;
        private boolean interrupted;

        Exchange(Map<String, Object> scope, Send send) {
            this.scope = scope;
            this.send = send;
            this.request = new LinkRequest(scope, decodeHeaders(scope.get("headers")));
        }

        private boolean valid() {
            try {
                authorize.authorize(request);
                return true;
            } catch (IllegalArgumentException | IOException | UncheckedIOException exc) {
                // Python catches (ValueError, OSError): LinkProfileError is a ValueError.
                reason = exc.getMessage() == null ? "" : exc.getMessage();
                revoke();
                return false;
            }
        }

        private void revoke() {
            stateLock.lock();
            try {
                revoked = true;
                if (appRunning && appThread != null && appThread != Thread.currentThread()) {
                    interrupted = true;
                    appThread.interrupt();
                }
            } finally {
                stateLock.unlock();
            }
        }

        private void reject() throws Exception {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", "LINK_BINDING_MISMATCH");
            error.put("message", reason);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", false);
            payload.put("error", error);
            byte[] body = PyJson.dumps(payload, false).getBytes(StandardCharsets.UTF_8);
            Map<String, Object> start = new LinkedHashMap<>();
            start.put("type", "http.response.start");
            start.put("status", 403);
            start.put("headers", List.of(
                    List.of("content-type".getBytes(StandardCharsets.ISO_8859_1),
                            "application/json".getBytes(StandardCharsets.ISO_8859_1)),
                    List.of("content-length".getBytes(StandardCharsets.ISO_8859_1),
                            String.valueOf(body.length).getBytes(StandardCharsets.ISO_8859_1))));
            send.send(start);
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("type", "http.response.body");
            message.put("body", body);
            send.send(message);
        }

        private void guardedSend(Map<String, Object> message) throws Exception {
            lock.lock();
            try {
                if (revoked || !valid()) {
                    // The watcher cancels the producer; do not let an inner exception handler replace
                    // this with a successful response.
                    throw new CancellationException("link authorization revoked");
                }
                send.send(message);
                Object type = message.get("type");
                if ("http.response.start".equals(type)) {
                    started = true;
                    Map<String, String> headers = decodeHeaders(message.get("headers"));
                    for (Map.Entry<String, String> header : headers.entrySet()) {
                        if ("content-length".equalsIgnoreCase(header.getKey())) {
                            contentLength = Long.parseLong(header.getValue().trim());
                        }
                    }
                } else if ("http.response.body".equals(type)) {
                    Object body = message.get("body");
                    sentBytes += body instanceof byte[] ? ((byte[]) body).length : 0;
                    finished = !PyCompat.truthy(PyCompat.get(message, "more_body", false));
                } else {
                    // Other message types are forwarded without bookkeeping.
                    return;
                }
            } finally {
                lock.unlock();
            }
        }

        void run(Receive receive) throws Exception {
            if (!valid()) {
                LOG.warn("rejected link binding: {}", reason);
                reject();
                return;
            }
            long periodNanos = Math.max(1L, (long) (checkInterval * 1_000_000_000L));
            ScheduledFuture<?> watch = watcher.scheduleWithFixedDelay(() -> {
                if (!revoked) {
                    valid();
                }
            }, periodNanos, periodNanos, TimeUnit.NANOSECONDS);
            Exception failure = null;
            stateLock.lock();
            try {
                appThread = Thread.currentThread();
                appRunning = true;
            } finally {
                stateLock.unlock();
            }
            try {
                app.call(scope, receive, this::guardedSend);
            } catch (Exception exc) {
                // Mirrors asyncio.gather(..., return_exceptions=True) after cancellation: the error is
                // only re-raised when the binding is still valid.
                failure = exc;
            } finally {
                watch.cancel(false);
                stateLock.lock();
                try {
                    appRunning = false;
                    if (interrupted) {
                        // Clear an interrupt delivered by the watcher so it does not leak to the caller.
                        Thread.interrupted();
                    }
                } finally {
                    stateLock.unlock();
                }
            }
            if (revoked) {
                finishRevoked();
                return;
            }
            if (failure != null) {
                throw failure;
            }
        }

        private void finishRevoked() throws Exception {
            LOG.warn("terminated in-flight link response: {}", reason);
            lock.lock();
            try {
                if (!started) {
                    reject();
                } else if (!finished) {
                    if (contentLength != null && sentBytes < contentLength) {
                        // Fixed-length downloads cannot be turned into a successful short response. Let the
                        // server abort the connection instead of sending bad framing.
                        throw new LinkProfileError("link authorization revoked during response");
                    }
                    // Cannot send another HTTP status after response.start. End the stream without
                    // sending any further application data.
                    Map<String, Object> end = new LinkedHashMap<>();
                    end.put("type", "http.response.body");
                    end.put("body", new byte[0]);
                    end.put("more_body", false);
                    send.send(end);
                } else {
                    // The response already completed; nothing more to send.
                    return;
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * The request view passed to the authorizer (Python {@code SimpleNamespace(scope, headers)}).
     *
     * @param scope request scope
     * @param headers request headers decoded as latin-1 (later duplicates win)
     */
    public record LinkRequest(Map<String, Object> scope, Map<String, String> headers) {
    }

    /** ASGI application. */
    @FunctionalInterface
    public interface Application {
        /**
         * Handles a call.
         *
         * @param scope scope
         * @param receive receive channel
         * @param send send channel
         * @throws Exception application failure
         */
        void call(Map<String, Object> scope, Receive receive, Send send) throws Exception;
    }

    /** ASGI receive channel. */
    @FunctionalInterface
    public interface Receive {
        /**
         * Receives the next request message.
         *
         * @return message
         * @throws Exception on failure or cancellation
         */
        Map<String, Object> receive() throws Exception;
    }

    /** ASGI send channel. */
    @FunctionalInterface
    public interface Send {
        /**
         * Sends a response message.
         *
         * @param message message
         * @throws Exception on failure or cancellation
         */
        void send(Map<String, Object> message) throws Exception;
    }

    /** Authorization callback; raises {@link LinkProfileError} (or an I/O error) when not authorized. */
    @FunctionalInterface
    public interface Authorizer {
        /**
         * Authorizes the request.
         *
         * @param request request
         * @throws IOException when authorization material cannot be read (Python {@code OSError})
         */
        void authorize(LinkRequest request) throws IOException;
    }
}
