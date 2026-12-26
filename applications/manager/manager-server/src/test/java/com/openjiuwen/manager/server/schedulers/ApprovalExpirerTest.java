/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schedulers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.fppt.jedismock.RedisServer;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.infrastructure.Settings;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Tests of {@link ApprovalExpirer} (port of manager_server/schedulers/approval_expirer.py): one replica per round
 * via the Redis {@code SET NX PX} lock, no lock without Redis, failures swallowed, lifecycle.
 *
 * @since 2026-12-18
 */
class ApprovalExpirerTest {
    private static final String LOCK_KEY = "pfx:manager:approval:expire-lock";

    private RedisServer redisServer;

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() throws IOException {
        redisServer = RedisServer.newRedisServer().start();
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(redisServer.getHost(), redisServer.getBindPort()));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
    }

    @AfterEach
    void tearDown() throws IOException {
        factory.destroy();
        redisServer.stop();
    }

    private ApprovalExpirer expirer(ApprovalService service, boolean isRedisConfigured) {
        String url = isRedisConfigured ? "redis://" + redisServer.getHost() + ":" + redisServer.getBindPort() : "";
        Map<String, String> env = Map.of("REDIS_URL", url, "REDIS_KEY_PREFIX", "pfx:");
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("redis", redis);
        return new ApprovalExpirer(service, new Settings(env::get), beans.getBeanProvider(StringRedisTemplate.class));
    }

    @Test
    void runRound_lockFree_takesLockWithTtlAndExpires() {
        // Given
        ApprovalService service = mock(ApprovalService.class);
        when(service.expireOverdueOrders()).thenReturn(2);

        // When
        expirer(service, true).runRound();

        // Then
        verify(service).expireOverdueOrders();
        assertThat(redis.opsForValue().get(LOCK_KEY)).isNotBlank();
        Long ttl = redis.getExpire(LOCK_KEY, TimeUnit.MILLISECONDS);
        assertThat(ttl).isBetween(1L, 240_000L);
    }

    @Test
    void runRound_lockHeldByAnotherReplica_skipsRound() {
        // Given
        redis.opsForValue().set(LOCK_KEY, "other-host");
        ApprovalService service = mock(ApprovalService.class);

        // When
        expirer(service, true).runRound();

        // Then
        verify(service, never()).expireOverdueOrders();
        assertThat(redis.opsForValue().get(LOCK_KEY)).isEqualTo("other-host");
    }

    @Test
    void runRound_redisNotConfigured_scansEveryRoundWithoutLock() {
        // Given
        ApprovalService service = mock(ApprovalService.class);
        ApprovalExpirer expirer = expirer(service, false);

        // When
        expirer.runRound();
        expirer.runRound();

        // Then
        verify(service, times(2)).expireOverdueOrders();
        assertThat(redis.hasKey(LOCK_KEY)).isFalse();
    }

    @Test
    void runRound_serviceFails_errorSwallowed() {
        // Given
        ApprovalService service = mock(ApprovalService.class);
        when(service.expireOverdueOrders()).thenThrow(new IllegalStateException("db down"));

        // When / Then
        assertThatCode(() -> expirer(service, false).runRound()).doesNotThrowAnyException();
    }

    @Test
    void start_firstRoundImmediately_stopEndsLoop() {
        // Given
        ApprovalService service = mock(ApprovalService.class);
        ApprovalExpirer expirer = expirer(service, false);

        // When
        expirer.start();

        // Then
        assertThat(expirer.isRunning()).isTrue();
        verify(service, timeout(5_000)).expireOverdueOrders();
        expirer.stop();
        assertThat(expirer.isRunning()).isFalse();
    }
}
