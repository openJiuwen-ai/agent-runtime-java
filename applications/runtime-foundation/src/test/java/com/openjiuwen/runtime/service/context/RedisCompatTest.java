/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.github.fppt.jedismock.RedisServer;

/**
 * Port of service/tests/unit_tests/test_redis_compat.py (EVAL-disabled classification, watch_cas
 * owner check / mismatch / concurrent rewrite, eval_or_watch lazy fallback and memo, backoff
 * bounds). The lock-backend, TickLock and SingleLeaderCoordinator cases exercise framework classes
 * that are not ported.
 *
 * @since 2026-12-18
 */
class RedisCompatTest {
    private static RedisServer server;

    private static LettuceConnectionFactory factory;

    private static LettuceConnectionFactory otherFactory;

    private static StringRedisTemplate redis;

    private static StringRedisTemplate other;

    @BeforeAll
    static void startServer() throws IOException {
        server = RedisServer.newRedisServer().start();
        factory = connect();
        otherFactory = connect();
        redis = new StringRedisTemplate(factory);
        other = new StringRedisTemplate(otherFactory);
    }

    private static LettuceConnectionFactory connect() {
        LettuceConnectionFactory created = new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(server.getHost(), server.getBindPort()));
        created.afterPropertiesSet();
        created.start();
        return created;
    }

    @AfterAll
    static void stopServer() throws IOException {
        factory.destroy();
        otherFactory.destroy();
        server.stop();
    }

    @Test
    void evalDisabledError_messages_classified() {
        assertThat(RedisCompat.evalDisabledError(
            "unknown command 'EVAL', with args beginning with: 'return 1' '1' 'x' ")).isTrue();
        assertThat(RedisCompat.evalDisabledError(
            new RedisSystemException("Error in execution",
                new IllegalStateException("NOPERM this user has no permissions to run the 'eval' command"))))
            .isTrue();
        assertThat(RedisCompat.evalDisabledError("user default has no permissions to run the eval command")).isTrue();
        assertThat(RedisCompat.evalDisabledError("ERR wrong number of arguments")).isFalse();
        assertThat(RedisCompat.evalDisabledError(new IllegalStateException("Connection reset by peer"))).isFalse();
        assertThat(RedisCompat.evalDisabledError("unknown command 'FLUSHALL'")).isFalse();
        assertThat(RedisCompat.evalDisabledError("Unknown command 'eval'")).isTrue();
    }

    @Test
    void watchCas_ownerMatchMismatchAndClobber_behavesLikeLua() {
        // Given
        redis.opsForValue().set("lk", "tok-a");

        // When / Then: owner matches -> transaction runs
        Optional<List<Object>> resp = RedisCompat.watchCas(redis, "lk", "tok-a", ops -> ops.delete("lk"));
        assertThat(resp).isPresent();
        assertThat(resp.get().get(0)).isIn(1L, true);
        assertThat(redis.opsForValue().get("lk")).isNull();

        // key gone -> GET is null != token -> untouched
        assertThat(RedisCompat.watchCas(redis, "lk", "tok-a", ops -> ops.delete("lk"))).isEmpty();

        // token mismatch (someone else holds the lock) -> not deleted
        redis.opsForValue().set("lk", "tok-b");
        assertThat(RedisCompat.watchCas(redis, "lk", "tok-a", ops -> ops.delete("lk"))).isEmpty();
        assertThat(redis.opsForValue().get("lk")).isEqualTo("tok-b");

        // rewritten after WATCH through another connection -> aborted, write set not applied
        Optional<List<Object>> clobbered = RedisCompat.watchCas(redis, "lk", "tok-b", ops -> {
            other.opsForValue().set("lk", "clobbered");
            ops.delete("lk");
        });
        assertThat(clobbered).isEmpty();
        assertThat(redis.opsForValue().get("lk")).isEqualTo("clobbered");
    }

    @Test
    void evalOrWatch_disabledEval_fallsBackAndMemoizes() {
        // Given
        Object client = new Object();
        AtomicInteger evalCalls = new AtomicInteger();
        AtomicInteger watchCalls = new AtomicInteger();

        // When: first call hits EVAL, falls back and memoizes
        String first = RedisCompat.evalOrWatch(client, () -> {
            evalCalls.incrementAndGet();
            throw new RedisSystemException("Error in execution",
                new IllegalStateException("ERR unknown command 'EVAL', with args beginning with:"));
        }, () -> {
            watchCalls.incrementAndGet();
            return "watched";
        }, "t");

        // Then
        assertThat(first).isEqualTo("watched");
        assertThat(evalCalls.get()).isEqualTo(1);
        assertThat(watchCalls.get()).isEqualTo(1);
        assertThat(RedisCompat.isEvalDisabled(client)).isTrue();

        // memo hit: straight to WATCH
        RedisCompat.evalOrWatch(client, () -> {
            evalCalls.incrementAndGet();
            return "eval";
        }, () -> {
            watchCalls.incrementAndGet();
            return "watched";
        }, "t");
        assertThat(evalCalls.get()).isEqualTo(1);
        assertThat(watchCalls.get()).isEqualTo(2);

        // memo can be cleared
        RedisCompat.markEvalDisabled(client, false);
        assertThat(RedisCompat.isEvalDisabled(client)).isFalse();

        // other errors propagate unchanged and do not memoize
        assertThatThrownBy(() -> RedisCompat.evalOrWatch(client, () -> {
            throw new IllegalStateException("boom");
        }, () -> "watched", "t")).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(RedisCompat.isEvalDisabled(client)).isFalse();
    }

    @Test
    void backoffDelay_attempts_withinBounds() {
        for (int attempt = 0; attempt < 10; attempt++) {
            double d = RedisCompat.backoffDelay(attempt);
            assertThat(d).isGreaterThanOrEqualTo(0.0).isLessThan(0.05);
        }
        assertThat(RedisCompat.backoffDelay(30)).isLessThan(0.05);
        assertThat(RedisCompat.backoffDelay(0, 2.0, 10.0)).isLessThan(0.01);
    }
}
