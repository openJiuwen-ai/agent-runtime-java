/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import io.lettuce.core.ClientOptions;

/**
 * Port of the build_redis_client cases of service/tests/unit_tests/test_network_timeouts.py and of
 * the cluster URL checks exercised by agent_runtime/scripts/verify_redis_cluster.py.
 *
 * @since 2026-12-18
 */
class BootstrapTest {
    @Test
    void buildRedisClient_defaults_injectTimeoutsAndKeepAlive() {
        // Given
        ServiceConfig cfg = ServiceConfig.builder().redisUrl("redis://127.0.0.1:6379/0").build();

        // When
        LettuceConnectionFactory factory = Bootstrap.buildRedisClient(cfg).orElseThrow();

        // Then
        assertThat(factory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofSeconds(5));
        ClientOptions options = factory.getClientConfiguration().getClientOptions().orElseThrow();
        assertThat(options.getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(options.getSocketOptions().isKeepAlive()).isTrue();
        assertThat(options.isPingBeforeActivateConnection()).isTrue();
        assertThat(options.getDisconnectedBehavior()).isEqualTo(ClientOptions.DisconnectedBehavior.ACCEPT_COMMANDS);
        assertThat(factory.getStandaloneConfiguration().getHostName()).isEqualTo("127.0.0.1");
        assertThat(factory.getStandaloneConfiguration().getDatabase()).isZero();
    }

    @Test
    void buildRedisClient_zeroValues_disableTimeoutsAndRetries() {
        // Given
        ServiceConfig cfg = ServiceConfig.builder().redisUrl("redis://127.0.0.1:6379/0")
            .redisSocketConnectTimeoutSeconds(0).redisSocketTimeoutSeconds(0).redisHealthCheckIntervalSeconds(0)
            .redisRetryAttempts(0).build();

        // When
        LettuceConnectionFactory factory = Bootstrap.buildRedisClient(cfg).orElseThrow();

        // Then
        ClientOptions options = factory.getClientConfiguration().getClientOptions().orElseThrow();
        assertThat(options.getSocketOptions().isKeepAlive()).isFalse();
        assertThat(options.isPingBeforeActivateConnection()).isFalse();
        assertThat(options.getDisconnectedBehavior()).isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }

    @Test
    void buildRedisClient_urlCredentialsAndTls_winOverConfig() {
        // Given
        ServiceConfig cfg = ServiceConfig.builder().redisUrl("rediss://user:p%40ss+1@cache.internal:6380/3")
            .redisUsername("other").redisPassword("other").build();

        // When
        LettuceConnectionFactory factory = Bootstrap.buildRedisClient(cfg).orElseThrow();

        // Then
        assertThat(factory.getClientConfiguration().isUseSsl()).isTrue();
        assertThat(factory.getStandaloneConfiguration().getPort()).isEqualTo(6380);
        assertThat(factory.getStandaloneConfiguration().getDatabase()).isEqualTo(3);
        assertThat(factory.getStandaloneConfiguration().getUsername()).isEqualTo("user");
        assertThat(new String(factory.getStandaloneConfiguration().getPassword().get())).isEqualTo("p@ss+1");
    }

    @Test
    void buildRedisClient_configCredentials_usedWhenUrlHasNone() {
        // Given
        ServiceConfig cfg = ServiceConfig.builder().redisUrl("redis://cache:6379").redisUsername("u")
            .redisPassword("pw").build();

        // When
        LettuceConnectionFactory factory = Bootstrap.buildRedisClient(cfg).orElseThrow();

        // Then
        assertThat(factory.getStandaloneConfiguration().getUsername()).isEqualTo("u");
        assertThat(new String(factory.getStandaloneConfiguration().getPassword().get())).isEqualTo("pw");
    }

    @Test
    void buildRedisClient_disabledUrl_returnsEmpty() {
        assertThat(Bootstrap.buildRedisClient(ServiceConfig.builder().redisUrl("").build())).isEmpty();
        assertThat(Bootstrap.buildRedisClient(ServiceConfig.builder().redisUrl("None").build())).isEmpty();
        assertThat(Bootstrap.buildRedisClient(ServiceConfig.builder().redisUrl("disabled").build())).isEmpty();
    }

    @Test
    void buildRedisClient_clusterUrl_buildsClusterFactory() {
        // Given
        ServiceConfig cfg = ServiceConfig.builder().redisUrl("redis+cluster://seed:7000").build();

        // When
        Optional<LettuceConnectionFactory> factory = Bootstrap.buildRedisClient(cfg);

        // Then
        assertThat(factory).isPresent();
        assertThat(factory.get().getClusterConfiguration()).isNotNull();
        assertThat(factory.get().getClusterConfiguration().getClusterNodes()).hasSize(1);
    }

    @Test
    void buildRedisClient_clusterUrlWithDb_failsFast() {
        for (String url : new String[] {"redis+cluster://seed:7000/2", "rediss+cluster://seed:7000/?db=1"}) {
            ServiceConfig cfg = ServiceConfig.builder().redisUrl(url).build();
            assertThatThrownBy(() -> Bootstrap.buildRedisClient(cfg))
                .isInstanceOf(RedisUnavailable.class)
                .hasMessageContaining("cannot create Redis client: redis cluster URL must not select a db");
        }
    }

    @Test
    void buildRedisClient_unsupportedScheme_raisesRedisUnavailable() {
        ServiceConfig cfg = ServiceConfig.builder().redisUrl("http://cache:6379").build();
        assertThatThrownBy(() -> Bootstrap.buildRedisClient(cfg))
            .isInstanceOf(RedisUnavailable.class).hasMessageContaining("cannot create Redis client");
    }

    @Test
    void shouldBootstrapDb_noneType_false() {
        assertThat(Bootstrap.shouldBootstrapDb(ServiceConfig.builder().build())).isFalse();
        assertThat(Bootstrap.shouldBootstrapDb(ServiceConfig.builder().dbType("sqlite").dbName(":memory:").build()))
            .isTrue();
    }
}
