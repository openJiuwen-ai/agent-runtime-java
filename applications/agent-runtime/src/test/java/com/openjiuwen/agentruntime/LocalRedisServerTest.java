/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;

/**
 * Tests of the local-mode in-process Redis (Python {@code FakeRedis()} in main.py build_resources).
 *
 * @since 2026-12-18
 */
class LocalRedisServerTest {
    @Test
    void start_connectionFactory_roundTripsValues() {
        // Given a started server and a factory pointing at it
        try (LocalRedisServer server = LocalRedisServer.start()) {
            LettuceConnectionFactory factory = server.connectionFactory();
            factory.afterPropertiesSet();
            factory.start();
            try {
                StringRedisTemplate redis = new StringRedisTemplate(factory);
                // When
                redis.opsForValue().set("k", "v");
                // Then
                assertThat(server.host()).isEqualTo("127.0.0.1");
                assertThat(redis.opsForValue().get("k")).isEqualTo("v");
            } finally {
                factory.destroy();
            }
        }
    }

    @Test
    void close_calledTwice_secondIsNoop() {
        // Given
        LocalRedisServer server = LocalRedisServer.start();
        // When
        server.close();
        server.close();
        // Then no exception
        assertThat(server.port()).isPositive();
    }

    @Test
    void localModeCondition_modeVariants_matchesOnlyLocal() {
        // Given / When / Then
        assertThat(matches(new MockEnvironment().withProperty("AGENT_RUNTIME_MODE", " LOCAL "))).isTrue();
        assertThat(matches(new MockEnvironment().withProperty("AGENT_RUNTIME_MODE", "server"))).isFalse();
        assertThat(matches(new MockEnvironment())).isFalse();
    }

    private static boolean matches(MockEnvironment env) {
        ConditionContext context = mock(ConditionContext.class);
        when(context.getEnvironment()).thenReturn(env);
        return new LocalRedisServer.LocalModeCondition().matches(context, null);
    }
}
