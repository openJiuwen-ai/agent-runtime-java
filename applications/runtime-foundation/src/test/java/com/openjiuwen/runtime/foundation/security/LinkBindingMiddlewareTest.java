/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Port of foundation/tests/unit_tests/test_link_stream_guard.py.
 *
 * @since 2026-12-18
 */
class LinkBindingMiddlewareTest {
    private static final LinkBindingMiddleware.Receive RECEIVE = () -> {
        new CountDownLatch(1).await();
        return Map.of();
    };

    private static Map<String, Object> scope() {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("type", "http");
        scope.put("path", "/stream");
        scope.put("headers", List.of());
        return scope;
    }

    private static Map<String, Object> message(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void call_unauthorized_rejectedBeforeApplication() throws Exception {
        // Given
        List<Map<String, Object>> messages = new ArrayList<>();
        try (LinkBindingMiddleware middleware = new LinkBindingMiddleware(
                (s, r, send) -> fail("unauthorized application called"),
                request -> {
                    throw new LinkProfileError("revoked");
                })) {
            // When
            middleware.call(scope(), RECEIVE, messages::add);
        }
        // Then
        assertThat(messages.get(0).get("status")).isEqualTo(403);
        Map<String, Object> body = PyCompat.asMap(PyCompat.loads((byte[]) messages.get(1).get("body")));
        assertThat(PyCompat.asMap(body.get("error")).get("code")).isEqualTo("LINK_BINDING_MISMATCH");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void call_revocation_stopsResponseAndRunsCleanup(boolean idle) throws Exception {
        // Given
        List<Map<String, Object>> messages = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean valid = new AtomicBoolean(true);
        AtomicBoolean cleaned = new AtomicBoolean(false);
        LinkBindingMiddleware.Application app = (s, r, send) -> {
            try {
                send.send(message("type", "http.response.start", "status", 200, "headers", List.of()));
                send.send(message("type", "http.response.body", "body", bytes("before"), "more_body", true));
                valid.set(false);
                if (idle) {
                    new CountDownLatch(1).await();
                } else {
                    send.send(message("type", "http.response.body", "body", bytes("must-not-leak"),
                            "more_body", true));
                }
            } finally {
                cleaned.set(true);
            }
        };
        try (LinkBindingMiddleware middleware = new LinkBindingMiddleware(app, request -> {
            if (!valid.get()) {
                throw new LinkProfileError("revoked");
            }
        }, 0.01)) {
            // When
            middleware.call(scope(), RECEIVE, messages::add);
        }
        // Then
        assertThat(cleaned).isTrue();
        List<String> bodies = new ArrayList<>();
        for (Map<String, Object> m : messages) {
            if ("http.response.body".equals(m.get("type"))) {
                bodies.add(new String((byte[]) m.get("body"), StandardCharsets.UTF_8));
            }
        }
        assertThat(bodies).containsExactly("before", "");
        assertThat(messages.get(messages.size() - 1).get("more_body")).isEqualTo(false);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void call_normalResponseAndNonHttp_passThrough() throws Exception {
        // Given
        List<Map<String, String>> called = new ArrayList<>();
        List<Map<String, Object>> messages = new ArrayList<>();
        LinkBindingMiddleware.Application app = (s, r, send) -> {
            if ("lifespan".equals(s.get("type"))) {
                return;
            }
            send.send(message("type", "http.response.start", "status", 200, "headers", List.of()));
            send.send(message("type", "http.response.body", "body", bytes("ok")));
        };
        try (LinkBindingMiddleware middleware = new LinkBindingMiddleware(app, request -> {
            assertThat(request.scope().get("type")).isEqualTo("http");
            called.add(request.headers());
        })) {
            // When
            middleware.call(scope(), RECEIVE, messages::add);
            middleware.call(new LinkedHashMap<>(Map.of("type", "lifespan")), RECEIVE, messages::add);
        }
        // Then
        assertThat(called).hasSize(3);
        assertThat(new String((byte[]) messages.get(messages.size() - 1).get("body"), StandardCharsets.UTF_8))
                .isEqualTo("ok");
    }

    @Test
    void call_applicationError_notHidden() {
        // Given
        LinkBindingMiddleware middleware = new LinkBindingMiddleware((s, r, send) -> {
            throw new IllegalStateException("business failure");
        }, request -> { });
        // When / Then
        LinkBindingMiddleware.Send send = m -> fail("must not turn business error into success");
        assertThatThrownBy(() -> middleware.call(scope(), RECEIVE, send))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("business failure");
        middleware.close();
    }

    @ParameterizedTest
    @ValueSource(doubles = {0, -1, Double.POSITIVE_INFINITY, Double.NaN})
    void constructor_invalidPollInterval_rejected(double interval) {
        assertThatThrownBy(() -> new LinkBindingMiddleware(null, null, interval))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void call_partialFixedLengthResponse_abortedNotCompleted() throws Exception {
        // Given
        AtomicBoolean active = new AtomicBoolean(true);
        List<Map<String, Object>> messages = new ArrayList<>();
        LinkBindingMiddleware.Application app = (s, r, send) -> {
            send.send(message("type", "http.response.start", "status", 200, "headers",
                    List.of(List.of(bytes("content-length"), bytes("10")))));
            send.send(message("type", "http.response.body", "body", bytes("a"), "more_body", true));
            active.set(false);
            send.send(message("type", "http.response.body", "body", bytes("secret123")));
        };
        try (LinkBindingMiddleware middleware = new LinkBindingMiddleware(app, request -> {
            if (!active.get()) {
                throw new LinkProfileError("revoked");
            }
        })) {
            // When / Then
            assertThatThrownBy(() -> middleware.call(scope(), RECEIVE, messages::add))
                    .isInstanceOf(LinkProfileError.class).hasMessageContaining("during response");
        }
        assertThat(messages).hasSize(2);
        assertThat(new String((byte[]) messages.get(1).get("body"), StandardCharsets.UTF_8)).isEqualTo("a");
    }
}
