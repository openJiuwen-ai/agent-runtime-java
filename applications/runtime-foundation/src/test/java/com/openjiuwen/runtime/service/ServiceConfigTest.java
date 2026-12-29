/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

/**
 * Port of service/tests/unit_tests/test_config.py, the config cases of
 * test_config_bootstrap.py and the Redis timeout config cases of test_network_timeouts.py.
 *
 * @since 2026-12-18
 */
class ServiceConfigTest {
    private final Map<String, String> env = new HashMap<>();

    @Test
    void fromEnv_unset_usesDefaults() {
        // When
        ServiceConfig cfg = ServiceConfig.fromEnv(env::get);

        // Then
        assertThat(cfg.host()).isEqualTo("0.0.0.0");
        assertThat(cfg.port()).isEqualTo(8090);
        assertThat(cfg.redisUrl()).isEqualTo("redis://localhost:6379/0");
        assertThat(cfg.keyPrefix()).isEqualTo("service");
        assertThat(cfg.title()).isEqualTo("service");
        assertThat(cfg.requestTimeoutSeconds()).isZero();
        assertThat(cfg.redisSocketConnectTimeoutSeconds()).isEqualTo(3.0);
        assertThat(cfg.redisSocketTimeoutSeconds()).isEqualTo(5.0);
        assertThat(cfg.redisHealthCheckIntervalSeconds()).isEqualTo(30);
        assertThat(cfg.redisRetryAttempts()).isEqualTo(3);
        assertThat(cfg.dbType()).isEqualTo("none");
        assertThat(cfg.dbPort()).isEqualTo(3306);
        assertThat(cfg.redisPassword()).isNull();
    }

    @Test
    void fromEnv_allSet_readsValues() {
        // Given
        env.put("OPENJIUWEN_SERVICE_HOST", "127.0.0.1");
        env.put("OPENJIUWEN_SERVICE_PORT", "9999");
        env.put("OPENJIUWEN_SERVICE_REDIS_URL", "redis://cache.internal:6380/3");
        env.put("OPENJIUWEN_SERVICE_REDIS_KEY_PREFIX", "prod-ns");
        env.put("OPENJIUWEN_SERVICE_TITLE", "echo-app");
        env.put("OPENJIUWEN_SERVICE_REQUEST_TIMEOUT_SECONDS", "2.5");
        env.put("REDIS_PASSWORD", "  secret  ");
        env.put("REDIS_USER", "   ");

        // When
        ServiceConfig cfg = ServiceConfig.fromEnv(env::get);

        // Then
        assertThat(cfg.host()).isEqualTo("127.0.0.1");
        assertThat(cfg.port()).isEqualTo(9999);
        assertThat(cfg.redisUrl()).isEqualTo("redis://cache.internal:6380/3");
        assertThat(cfg.keyPrefix()).isEqualTo("prod-ns");
        assertThat(cfg.title()).isEqualTo("echo-app");
        assertThat(cfg.requestTimeoutSeconds()).isEqualTo(2.5);
        assertThat(cfg.redisPassword()).isEqualTo("secret");
        assertThat(cfg.redisUsername()).isNull();
    }

    @Test
    void fromEnv_invalidPort_failsFast() {
        env.put("OPENJIUWEN_SERVICE_PORT", "not-a-port");
        assertThatThrownBy(() -> ServiceConfig.fromEnv(env::get)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fromEnv_invalidRequestTimeout_failsFast() {
        for (String value : List.of("invalid", "-1", "nan", "inf")) {
            env.put("OPENJIUWEN_SERVICE_REQUEST_TIMEOUT_SECONDS", value);
            assertThatThrownBy(() -> ServiceConfig.fromEnv(env::get))
                .as(value).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void fromEnv_extendedFields_parsed() {
        // Given
        env.put("OPENJIUWEN_SERVICE_ETCD_ENDPOINTS", "https://etcd-a:2379,etcd-b:22379");
        env.put("OPENJIUWEN_SERVICE_LOCK_BACKEND", "ETCD");
        env.put("OPENJIUWEN_SERVICE_CACHE_BACKEND", "redis");
        env.put("OPENJIUWEN_SERVICE_DEPLOY_REPLICAS", "2");

        // When
        ServiceConfig config = ServiceConfig.fromEnv(env::get);

        // Then
        assertThat(config.etcdEndpoints()).containsExactly("https://etcd-a:2379", "etcd-b:22379");
        assertThat(config.lockBackend()).isEqualTo("etcd");
        assertThat(config.cacheBackend()).isEqualTo("redis");
        assertThat(config.multiReplica()).isTrue();
        assertThat(config.etcdConfigured()).isTrue();
    }

    @Test
    void builder_incompleteOrOutOfRange_rejectedWithPythonMessage() {
        assertRejected(b -> b.lockBackend("etcd"), "etcd_endpoints");
        assertRejected(b -> b.deployReplicas(2).lockBackend("memory"), "multiple replicas");
        assertRejected(b -> b.dbType("mysql"), "db_host");
        assertRejected(b -> b.cacheBackend("redis").redisUrl(""), "redis_url");
        assertRejected(b -> b.lockRenewRatio(1.1), "less than or equal");
        assertRejected(b -> b.dbType("sqlite"), "db_name is required for db_type=sqlite");
        assertRejected(b -> b.port(0), "port must be an integer between 1 and 65535");
        assertRejected(b -> b.lockBackend("zk"), "lock_backend must be one of auto, etcd, memory, redis");
        assertRejected(b -> b.etcdUsername("u"), "etcd_username and etcd_password must be configured together");
        assertRejected(b -> b.etcdEndpoints("ftp://x"), "invalid etcd endpoint: 'ftp://x'");
        assertRejected(b -> b.etcdEndpoints(" , "), "at least one endpoint");
        assertRejected(b -> b.etcdEndpoints("etcd:99999"), "Port out of range 0-65535");
    }

    private static void assertRejected(Consumer<ServiceConfig.Builder> customizer, String message) {
        ServiceConfig.Builder builder = ServiceConfig.builder();
        customizer.accept(builder);
        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    @Test
    void fromEnv_redisTimeouts_readFromEnv() {
        // Given
        env.put("OPENJIUWEN_SERVICE_REDIS_SOCKET_CONNECT_TIMEOUT_SECONDS", "2");
        env.put("OPENJIUWEN_SERVICE_REDIS_SOCKET_TIMEOUT_SECONDS", "8");
        env.put("OPENJIUWEN_SERVICE_REDIS_HEALTH_CHECK_INTERVAL_SECONDS", "15");
        env.put("OPENJIUWEN_SERVICE_REDIS_RETRY_ATTEMPTS", "5");

        // When
        ServiceConfig config = ServiceConfig.fromEnv(env::get);

        // Then
        assertThat(config.redisSocketConnectTimeoutSeconds()).isEqualTo(2.0);
        assertThat(config.redisSocketTimeoutSeconds()).isEqualTo(8.0);
        assertThat(config.redisHealthCheckIntervalSeconds()).isEqualTo(15);
        assertThat(config.redisRetryAttempts()).isEqualTo(5);
    }

    @Test
    void builder_negativeRedisTimeouts_rejected() {
        assertRejected(b -> b.redisSocketConnectTimeoutSeconds(-1), "redis_socket_connect_timeout_seconds");
        assertRejected(b -> b.redisSocketTimeoutSeconds(-1), "redis_socket_timeout_seconds");
        assertRejected(b -> b.redisHealthCheckIntervalSeconds(-1), "redis_health_check_interval_seconds");
        assertRejected(b -> b.redisRetryAttempts(-1), "redis_retry_attempts");
    }

    @Test
    void fromEnv_dbPortDefault_followsDbType() {
        // Given
        env.put("OPENJIUWEN_SERVICE_DB_TYPE", "postgresql");
        env.put("OPENJIUWEN_SERVICE_DB_HOST", "h");
        env.put("OPENJIUWEN_SERVICE_DB_NAME", "n");
        env.put("OPENJIUWEN_SERVICE_DB_USER", "u");

        // When / Then
        assertThat(ServiceConfig.fromEnv(env::get).dbPort()).isEqualTo(5432);
        env.put("OPENJIUWEN_SERVICE_DB_TYPE", "mysql");
        assertThat(ServiceConfig.fromEnv(env::get).dbPort()).isEqualTo(3306);
    }

    @Test
    void parseEtcdEndpoint_variants_parsedLikePython() {
        assertThat(ServiceConfig.parseEtcdEndpoint("etcd-b:22379"))
            .isEqualTo(new ServiceConfig.EtcdEndpoint("http", "etcd-b", 22379));
        assertThat(ServiceConfig.parseEtcdEndpoint("GRPCS://Etcd-A").port()).isEqualTo(2379);
        assertThat(ServiceConfig.parseEtcdEndpoint("https://[::1]:2380").host()).isEqualTo("::1");
        assertThat(ServiceConfig.parseEtcdEndpoint("https://etcd:0").port()).isEqualTo(2379);
        assertThat(ServiceConfig.parseEtcdEndpoint("grpcs://etcd").tls()).isTrue();
    }

    @Test
    void fromMap_managerSettingsSubset_ignoresUnknownKeys() {
        // Given: manager_server passes its own settings object; coerce_config keeps known fields
        Map<String, Object> settings = new HashMap<>();
        settings.put("redis_url", "redis://r:6379/1");
        settings.put("redis_username", "");
        settings.put("redis_password", "pw");
        settings.put("db_type", "sqlite");
        settings.put("db_name", "manager");
        settings.put("db_port", 3306);
        settings.put("rest_port", 8765);

        // When
        ServiceConfig cfg = Bootstrap.coerceConfig(settings);

        // Then
        assertThat(cfg.redisUrl()).isEqualTo("redis://r:6379/1");
        assertThat(cfg.redisPassword()).isEqualTo("pw");
        assertThat(cfg.dbType()).isEqualTo("sqlite");
        assertThat(cfg.port()).isEqualTo(8090);
        assertThat(cfg.toBuilder().build().dbName()).isEqualTo("manager");
    }
}
