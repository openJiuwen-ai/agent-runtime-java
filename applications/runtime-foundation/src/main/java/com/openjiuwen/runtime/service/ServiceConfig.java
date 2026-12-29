/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

/**
 * Port of service/config.py (ServiceConfig): deployment configuration driven by environment
 * variables with descriptive names. Every value has a safe default that runs locally. The common
 * prefix {@code OPENJIUWEN_SERVICE_} avoids clashing with the generic {@code HOST}/{@code PORT}
 * of foundation.
 *
 * <table>
 * <caption>Main environment variables</caption>
 * <tr><th>Variable</th><th>Meaning</th><th>Default</th></tr>
 * <tr><td>OPENJIUWEN_SERVICE_HOST</td><td>listen address</td><td>0.0.0.0</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_PORT</td><td>listen port</td><td>8090</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REDIS_URL</td><td>coordination Redis URL</td><td>redis://localhost:6379/0</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REDIS_KEY_PREFIX</td><td>Redis key namespace prefix</td><td>service</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_TITLE</td><td>service title (OpenAPI/logs)</td><td>service</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REQUEST_TIMEOUT_SECONDS</td><td>request timeout, 0 = no deadline</td>
 * <td>0</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REDIS_SOCKET_CONNECT_TIMEOUT_SECONDS</td><td>Redis connect timeout,
 * 0 = unlimited</td><td>3</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REDIS_SOCKET_TIMEOUT_SECONDS</td><td>Redis command socket timeout,
 * 0 = unlimited</td><td>5</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REDIS_HEALTH_CHECK_INTERVAL_SECONDS</td><td>idle-connection PING
 * interval, 0 = off</td><td>30</td></tr>
 * <tr><td>OPENJIUWEN_SERVICE_REDIS_RETRY_ATTEMPTS</td><td>command retries on connection errors,
 * 0 = off</td><td>3</td></tr>
 * </table>
 *
 * <p>Invalid values raise {@link IllegalArgumentException} (Python {@code ValueError}) with the
 * Python message.
 *
 * @since 2026-12-18
 */
public final class ServiceConfig {
    /** All Python field names, in declaration order (keys accepted by {@link #fromMap(Map)}). */
    public static final List<String> FIELD_NAMES = List.of(
        "host", "port", "redis_url", "redis_password", "redis_username", "key_prefix", "title",
        "request_timeout_seconds", "redis_socket_connect_timeout_seconds", "redis_socket_timeout_seconds",
        "redis_health_check_interval_seconds", "redis_retry_attempts", "lock_backend", "lock_key_prefix",
        "lock_ttl_seconds", "lock_wait_seconds", "lock_renew_ratio", "lock_release_timeout_seconds",
        "deploy_replicas", "etcd_endpoints", "etcd_username", "etcd_password", "etcd_ca_cert", "etcd_cert",
        "etcd_key", "etcd_connect_timeout_seconds", "cache_backend", "cache_key_prefix", "cache_default_ttl_seconds",
        "cache_max_entries", "db_type", "db_host", "db_port", "db_name", "db_user", "db_password", "pg_schema");

    private static final Set<String> SQLITE_TYPES = Set.of("sqlite");

    private static final Set<String> POSTGRESQL_TYPES = Set.of("postgresql", "postgres", "pg");

    private static final int DEFAULT_ETCD_PORT = 2379;

    private static final int MAX_PORT = 65535;

    private final String host;

    private final int port;

    private final String redisUrl;

    private final String redisPassword;

    private final String redisUsername;

    private final String keyPrefix;

    private final String title;

    private final double requestTimeoutSeconds;

    private final double redisSocketConnectTimeoutSeconds;

    private final double redisSocketTimeoutSeconds;

    private final int redisHealthCheckIntervalSeconds;

    private final int redisRetryAttempts;

    private final String lockBackend;

    private final String lockKeyPrefix;

    private final double lockTtlSeconds;

    private final double lockWaitSeconds;

    private final double lockRenewRatio;

    private final double lockReleaseTimeoutSeconds;

    private final int deployReplicas;

    private final List<String> etcdEndpoints;

    private final String etcdUsername;

    private final String etcdPassword;

    private final String etcdCaCert;

    private final String etcdCert;

    private final String etcdKey;

    private final double etcdConnectTimeoutSeconds;

    private final String cacheBackend;

    private final String cacheKeyPrefix;

    private final double cacheDefaultTtlSeconds;

    private final int cacheMaxEntries;

    private final String dbType;

    private final String dbHost;

    private final int dbPort;

    private final String dbName;

    private final String dbUser;

    private final String dbPassword;

    private final String pgSchema;
    private ServiceConfig(Builder b) {
        this.host = b.host;
        this.port = b.port;
        this.redisUrl = b.redisUrl;
        this.redisPassword = b.redisPassword;
        this.redisUsername = b.redisUsername;
        this.keyPrefix = b.keyPrefix;
        this.title = b.title;
        this.requestTimeoutSeconds = b.requestTimeoutSeconds;
        this.redisSocketConnectTimeoutSeconds = b.redisSocketConnectTimeoutSeconds;
        this.redisSocketTimeoutSeconds = b.redisSocketTimeoutSeconds;
        this.redisHealthCheckIntervalSeconds = b.redisHealthCheckIntervalSeconds;
        this.redisRetryAttempts = b.redisRetryAttempts;
        this.lockKeyPrefix = b.lockKeyPrefix;
        this.lockTtlSeconds = b.lockTtlSeconds;
        this.lockWaitSeconds = b.lockWaitSeconds;
        this.lockRenewRatio = b.lockRenewRatio;
        this.lockReleaseTimeoutSeconds = b.lockReleaseTimeoutSeconds;
        this.deployReplicas = b.deployReplicas;
        this.etcdUsername = b.etcdUsername;
        this.etcdPassword = b.etcdPassword;
        this.etcdCaCert = b.etcdCaCert;
        this.etcdCert = b.etcdCert;
        this.etcdKey = b.etcdKey;
        this.etcdConnectTimeoutSeconds = b.etcdConnectTimeoutSeconds;
        this.cacheKeyPrefix = b.cacheKeyPrefix;
        this.cacheDefaultTtlSeconds = b.cacheDefaultTtlSeconds;
        this.cacheMaxEntries = b.cacheMaxEntries;
        this.dbHost = b.dbHost;
        this.dbPort = b.dbPort;
        this.dbName = b.dbName;
        this.dbUser = b.dbUser;
        this.dbPassword = b.dbPassword;
        this.pgSchema = b.pgSchema;
        this.lockBackend = String.valueOf(b.lockBackend).strip().toLowerCase(Locale.ROOT);
        this.cacheBackend = String.valueOf(b.cacheBackend).strip().toLowerCase(Locale.ROOT);
        this.dbType = String.valueOf(b.dbType).strip().toLowerCase(Locale.ROOT);
        validateScalars();
        this.etcdEndpoints = resolveEndpoints(b);
        validateCrossField();
    }

    private static List<String> resolveEndpoints(Builder b) {
        if (b.etcdEndpointsText != null) {
            return parseEndpoints(b.etcdEndpointsText);
        }
        if (b.etcdEndpoints == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String value : b.etcdEndpoints) {
            String text = String.valueOf(value).strip();
            if (!text.isEmpty()) {
                values.add(text);
            }
        }
        if (!values.isEmpty()) {
            parseEndpoints(String.join(",", values));
        }
        return List.copyOf(values);
    }

    private void validateScalars() {
        validatePort("port", port);
        validatePort("db_port", dbPort);
        validateNonNegative("request_timeout_seconds", requestTimeoutSeconds);
        validateNonNegative("redis_socket_connect_timeout_seconds", redisSocketConnectTimeoutSeconds);
        validateNonNegative("redis_socket_timeout_seconds", redisSocketTimeoutSeconds);
        validateNonNegativeInt("redis_health_check_interval_seconds", redisHealthCheckIntervalSeconds);
        validateNonNegativeInt("redis_retry_attempts", redisRetryAttempts);
        validateChoice("lock_backend", lockBackend, Set.of("auto", "etcd", "redis", "memory"));
        validateChoice("cache_backend", cacheBackend, Set.of("memory", "redis", "none"));
        validateChoice("db_type", dbType, Set.of("mysql", "mariadb", "postgresql", "sqlite", "none"));
        validatePositive("lock_ttl_seconds", lockTtlSeconds);
        validateNonNegative("lock_wait_seconds", lockWaitSeconds);
        validatePositive("lock_renew_ratio", lockRenewRatio);
        if (lockRenewRatio > 1) {
            throw new IllegalArgumentException("lock_renew_ratio must be less than or equal to 1");
        }
        validatePositive("lock_release_timeout_seconds", lockReleaseTimeoutSeconds);
        validatePositiveInt("deploy_replicas", deployReplicas);
        validatePositive("etcd_connect_timeout_seconds", etcdConnectTimeoutSeconds);
        validatePositive("cache_default_ttl_seconds", cacheDefaultTtlSeconds);
        validatePositiveInt("cache_max_entries", cacheMaxEntries);
        if (lockKeyPrefix.strip().isEmpty()) {
            throw new IllegalArgumentException("lock_key_prefix must not be empty");
        }
        if (cacheKeyPrefix.strip().isEmpty()) {
            throw new IllegalArgumentException("cache_key_prefix must not be empty");
        }
    }

    private void validateCrossField() {
        if ((etcdUsername == null) != (etcdPassword == null)) {
            throw new IllegalArgumentException("etcd_username and etcd_password must be configured together");
        }
        if ((etcdCert == null) != (etcdKey == null)) {
            throw new IllegalArgumentException("etcd_cert and etcd_key must be configured together");
        }
        if ("etcd".equals(lockBackend) && etcdEndpoints.isEmpty()) {
            throw new IllegalArgumentException("etcd_endpoints is required for lock_backend=etcd");
        }
        if ("redis".equals(lockBackend) && isEmpty(redisUrl)) {
            throw new IllegalArgumentException("redis_url is required for lock_backend=redis");
        }
        if ("redis".equals(cacheBackend) && isEmpty(redisUrl)) {
            throw new IllegalArgumentException("redis_url is required for cache_backend=" + cacheBackend);
        }
        if (deployReplicas > 1 && "memory".equals(lockBackend)) {
            throw new IllegalArgumentException("memory lock backend cannot be used with multiple replicas");
        }
        if (Set.of("mysql", "mariadb", "postgresql").contains(dbType)) {
            List<String> missing = new ArrayList<>();
            if (isEmpty(dbHost)) {
                missing.add("db_host");
            }
            if (isEmpty(dbName)) {
                missing.add("db_name");
            }
            if (isEmpty(dbUser)) {
                missing.add("db_user");
            }
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException(String.join(", ", missing) + " is required for db_type=" + dbType);
            }
        }
        if (isSqlite(dbType) && isEmpty(dbName)) {
            throw new IllegalArgumentException("db_name is required for db_type=sqlite");
        }
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static void validatePort(String name, int value) {
        if (value < 1 || value > MAX_PORT) {
            throw new IllegalArgumentException(name + " must be an integer between 1 and 65535");
        }
    }

    private static void validatePositive(String name, double value) {
        if (!Double.isFinite(value) || value <= 0) {
            throw new IllegalArgumentException(name + " must be a finite positive number");
        }
    }

    private static void validateNonNegative(String name, double value) {
        if (!Double.isFinite(value) || value < 0) {
            throw new IllegalArgumentException(name + " must be a finite non-negative number");
        }
    }

    private static void validatePositiveInt(String name, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be a positive integer");
        }
    }

    private static void validateNonNegativeInt(String name, int value) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be a non-negative integer");
        }
    }

    private static void validateChoice(String name, String value, Set<String> choices) {
        if (!choices.contains(value.strip().toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(name + " must be one of " + String.join(", ", new TreeSet<>(choices)));
        }
    }

    /**
     * Splits and validates comma-separated etcd endpoints.
     *
     * @param value comma-separated endpoints
     * @return the stripped, non-empty endpoints
     * @throws IllegalArgumentException when none is given or one is invalid
     */
    static List<String> parseEndpoints(String value) {
        List<String> endpoints = new ArrayList<>();
        for (String item : value.split(",", -1)) {
            String text = item.strip();
            if (!text.isEmpty()) {
                endpoints.add(text);
            }
        }
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("etcd_endpoints must contain at least one endpoint");
        }
        for (String endpoint : endpoints) {
            parseEtcdEndpoint(endpoint);
        }
        return List.copyOf(endpoints);
    }

    /**
     * Port of {@code parse_etcd_endpoint} (service/context/locks/backends/etcd.py): accepts
     * {@code http}, {@code https}, {@code grpc}, {@code grpcs} (a missing scheme means
     * {@code http}); the default port is 2379.
     *
     * @param endpoint endpoint text
     * @return scheme, host and port
     * @throws IllegalArgumentException for an invalid endpoint
     */
    public static EtcdEndpoint parseEtcdEndpoint(String endpoint) {
        String value = endpoint.strip();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("etcd endpoint must not be empty");
        }
        String url = value.contains("://") ? value : "http://" + value;
        int schemeEnd = url.indexOf(':');
        String scheme = url.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String rest = url.substring(schemeEnd + 1);
        String netloc = "";
        if (rest.startsWith("//")) {
            int end = rest.length();
            for (char stop : new char[] {'/', '?', '#'}) {
                int idx = rest.indexOf(stop, 2);
                if (idx >= 0 && idx < end) {
                    end = idx;
                }
            }
            netloc = rest.substring(2, end);
        }
        String hostInfo = netloc.substring(netloc.lastIndexOf('@') + 1);
        String host;
        String portText;
        if (hostInfo.startsWith("[")) {
            int close = hostInfo.indexOf(']');
            host = close < 0 ? "" : hostInfo.substring(1, close);
            String after = close < 0 ? "" : hostInfo.substring(close + 1);
            portText = after.startsWith(":") ? after.substring(1) : "";
        } else {
            int colon = hostInfo.indexOf(':');
            host = colon < 0 ? hostInfo : hostInfo.substring(0, colon);
            portText = colon < 0 ? "" : hostInfo.substring(colon + 1);
        }
        host = host.toLowerCase(Locale.ROOT);
        int port = 0;
        if (!portText.isEmpty()) {
            if (!portText.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
                throw new IllegalArgumentException("Port could not be cast to integer value as '" + portText + "'");
            }
            long parsed = Long.parseLong(portText.length() > 10 ? "99999999999" : portText);
            if (parsed > MAX_PORT) {
                throw new IllegalArgumentException("Port out of range 0-65535");
            }
            port = (int) parsed;
        }
        if (!Set.of("http", "https", "grpc", "grpcs").contains(scheme) || host.isEmpty()) {
            throw new IllegalArgumentException("invalid etcd endpoint: '" + endpoint + "'");
        }
        int resolved = port == 0 ? DEFAULT_ETCD_PORT : port;
        return new EtcdEndpoint(scheme, host, resolved);
    }

    private static boolean isSqlite(String dbType) {
        return SQLITE_TYPES.contains(dbType == null ? "" : dbType.strip().toLowerCase(Locale.ROOT));
    }

    private static boolean isPostgresql(String dbType) {
        return POSTGRESQL_TYPES.contains(dbType == null ? "" : dbType.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Reads the configuration from {@code System.getenv}; invalid values fail fast.
     *
     * @return the configuration
     */
    public static ServiceConfig fromEnv() {
        return fromEnv(System::getenv);
    }

    /**
     * Reads the configuration through an environment lookup (Spring apps pass
     * {@code environment::getProperty} so {@code .env} files apply); invalid values fail fast.
     *
     * @param env lookup returning {@code null} for unset variables
     * @return the configuration
     * @throws IllegalArgumentException for invalid values
     */
    public static ServiceConfig fromEnv(UnaryOperator<String> env) {
        String endpoints = getenv(env, "OPENJIUWEN_SERVICE_ETCD_ENDPOINTS", "");
        String dbType = getenv(env, "OPENJIUWEN_SERVICE_DB_TYPE", "none");
        Builder b = builder()
            .host(getenv(env, "OPENJIUWEN_SERVICE_HOST", "0.0.0.0"))
            .port(pyInt(getenv(env, "OPENJIUWEN_SERVICE_PORT", "8090")))
            .redisUrl(getenv(env, "OPENJIUWEN_SERVICE_REDIS_URL", "redis://localhost:6379/0"))
            .redisPassword(emptyToNull(getenv(env, "REDIS_PASSWORD", "").strip()))
            .redisUsername(emptyToNull(getenv(env, "REDIS_USER", "").strip()))
            .keyPrefix(getenv(env, "OPENJIUWEN_SERVICE_REDIS_KEY_PREFIX", "service"))
            .title(getenv(env, "OPENJIUWEN_SERVICE_TITLE", "service"))
            .requestTimeoutSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_REQUEST_TIMEOUT_SECONDS", "0.0")))
            .redisSocketConnectTimeoutSeconds(
                pyFloat(getenv(env, "OPENJIUWEN_SERVICE_REDIS_SOCKET_CONNECT_TIMEOUT_SECONDS", "3.0")))
            .redisSocketTimeoutSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_REDIS_SOCKET_TIMEOUT_SECONDS", "5.0")))
            .redisHealthCheckIntervalSeconds(
                pyInt(getenv(env, "OPENJIUWEN_SERVICE_REDIS_HEALTH_CHECK_INTERVAL_SECONDS", "30")))
            .redisRetryAttempts(pyInt(getenv(env, "OPENJIUWEN_SERVICE_REDIS_RETRY_ATTEMPTS", "3")))
            .lockBackend(getenv(env, "OPENJIUWEN_SERVICE_LOCK_BACKEND", "auto").toLowerCase(Locale.ROOT))
            .lockKeyPrefix(getenv(env, "OPENJIUWEN_SERVICE_LOCK_KEY_PREFIX", "service:lock"))
            .lockTtlSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_LOCK_TTL_SECONDS", "30.0")))
            .lockWaitSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_LOCK_WAIT_SECONDS", "0.0")))
            .lockRenewRatio(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_LOCK_RENEW_RATIO", "0.333")))
            .lockReleaseTimeoutSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_LOCK_RELEASE_TIMEOUT_SECONDS", "3.0")))
            .deployReplicas(pyInt(getenv(env, "OPENJIUWEN_SERVICE_DEPLOY_REPLICAS", "1")))
            .etcdEndpoints(endpoints.strip().isEmpty() ? List.of() : parseEndpoints(endpoints))
            .etcdUsername(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_ETCD_USERNAME", "")))
            .etcdPassword(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_ETCD_PASSWORD", "")))
            .etcdCaCert(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_ETCD_CA_CERT", "")))
            .etcdCert(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_ETCD_CERT", "")))
            .etcdKey(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_ETCD_KEY", "")))
            .etcdConnectTimeoutSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_ETCD_CONNECT_TIMEOUT_SECONDS", "5.0")))
            .cacheBackend(getenv(env, "OPENJIUWEN_SERVICE_CACHE_BACKEND", "memory").toLowerCase(Locale.ROOT))
            .cacheKeyPrefix(getenv(env, "OPENJIUWEN_SERVICE_CACHE_KEY_PREFIX", "service:cache"))
            .cacheDefaultTtlSeconds(pyFloat(getenv(env, "OPENJIUWEN_SERVICE_CACHE_DEFAULT_TTL_SECONDS", "300.0")))
            .cacheMaxEntries(pyInt(getenv(env, "OPENJIUWEN_SERVICE_CACHE_MAX_ENTRIES", "1000")))
            .dbType(dbType.toLowerCase(Locale.ROOT))
            .dbHost(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_DB_HOST", "")))
            // The port defaults by db_type: mysql 3306 / postgresql 5432 (an explicit value wins).
            .dbPort(pyInt(getenv(env, "OPENJIUWEN_SERVICE_DB_PORT", isPostgresql(dbType) ? "5432" : "3306")))
            .dbName(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_DB_NAME", "")))
            .dbUser(emptyToNull(getenv(env, "OPENJIUWEN_SERVICE_DB_USER", "")))
            .dbPassword(env.apply("OPENJIUWEN_SERVICE_DB_PASSWORD"))
            .pgSchema(getenv(env, "OPENJIUWEN_SERVICE_PG_SCHEMA", "public"));
        return b.build();
    }

    private static String getenv(UnaryOperator<String> env, String name, String fallback) {
        String value = env.apply(name);
        return value == null ? fallback : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * Python {@code int(text)} for environment values.
     */
    private static int pyInt(String text) {
        String value = text.strip();
        if (!value.matches("[+-]?\\d+(_\\d+)*")) {
            throw new IllegalArgumentException("invalid literal for int() with base 10: '" + text + "'");
        }
        return Integer.parseInt(value.replace("_", "").replaceFirst("^\\+", ""));
    }

    /**
     * Python {@code float(text)} for environment values (accepts inf/nan spellings).
     */
    private static double pyFloat(String text) {
        String value = text.strip().toLowerCase(Locale.ROOT).replace("_", "");
        switch (value) {
            case "inf":
            case "+inf":
            case "infinity":
            case "+infinity":
                return Double.POSITIVE_INFINITY;
            case "-inf":
            case "-infinity":
                return Double.NEGATIVE_INFINITY;
            case "nan":
            case "+nan":
            case "-nan":
                return Double.NaN;
            default:
                if (!value.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)(e[+-]?\\d+)?")) {
                    throw new IllegalArgumentException("could not convert string to float: '" + text + "'");
                }
                return Double.parseDouble(value);
        }
    }

    /**
     * Port of {@code coerce_config} for mappings: builds a configuration from the entries whose key
     * is a {@link #FIELD_NAMES field name}; other keys are ignored.
     *
     * @param settings mapping keyed by Python field names
     * @return the configuration
     * @throws IllegalArgumentException for invalid values
     */
    public static ServiceConfig fromMap(Map<String, ?> settings) {
        Builder b = builder();
        for (Map.Entry<String, ?> entry : settings.entrySet()) {
            String name = entry.getKey();
            Object value = entry.getValue();
            switch (name) {
            case "host":
                b.host(asString(value));
                break;
            case "port":
                b.port(asInt(name, value));
                break;
            case "redis_url":
                b.redisUrl(asString(value));
                break;
            case "redis_password":
                b.redisPassword(asString(value));
                break;
            case "redis_username":
                b.redisUsername(asString(value));
                break;
            case "key_prefix":
                b.keyPrefix(asString(value));
                break;
            case "title":
                b.title(asString(value));
                break;
            case "request_timeout_seconds":
                b.requestTimeoutSeconds(asDouble(name, value));
                break;
            case "redis_socket_connect_timeout_seconds":
                b.redisSocketConnectTimeoutSeconds(asDouble(name, value));
                break;
            case "redis_socket_timeout_seconds":
                b.redisSocketTimeoutSeconds(asDouble(name, value));
                break;
            case "redis_health_check_interval_seconds":
                b.redisHealthCheckIntervalSeconds(asInt(name, value));
                break;
            case "redis_retry_attempts":
                b.redisRetryAttempts(asInt(name, value));
                break;
            case "lock_backend":
                b.lockBackend(asString(value));
                break;
            case "lock_key_prefix":
                b.lockKeyPrefix(asString(value));
                break;
            case "lock_ttl_seconds":
                b.lockTtlSeconds(asDouble(name, value));
                break;
            case "lock_wait_seconds":
                b.lockWaitSeconds(asDouble(name, value));
                break;
            case "lock_renew_ratio":
                b.lockRenewRatio(asDouble(name, value));
                break;
            case "lock_release_timeout_seconds":
                b.lockReleaseTimeoutSeconds(asDouble(name, value));
                break;
            case "deploy_replicas":
                b.deployReplicas(asInt(name, value));
                break;
            case "etcd_endpoints":
                if (value instanceof String) {
                    b.etcdEndpoints((String) value);
                } else if (value == null) {
                    b.etcdEndpoints((List<String>) null);
                } else {
                    b.etcdEndpoints(asStringList(value));
                }
                break;
            case "etcd_username":
                b.etcdUsername(asString(value));
                break;
            case "etcd_password":
                b.etcdPassword(asString(value));
                break;
            case "etcd_ca_cert":
                b.etcdCaCert(asString(value));
                break;
            case "etcd_cert":
                b.etcdCert(asString(value));
                break;
            case "etcd_key":
                b.etcdKey(asString(value));
                break;
            case "etcd_connect_timeout_seconds":
                b.etcdConnectTimeoutSeconds(asDouble(name, value));
                break;
            case "cache_backend":
                b.cacheBackend(asString(value));
                break;
            case "cache_key_prefix":
                b.cacheKeyPrefix(asString(value));
                break;
            case "cache_default_ttl_seconds":
                b.cacheDefaultTtlSeconds(asDouble(name, value));
                break;
            case "cache_max_entries":
                b.cacheMaxEntries(asInt(name, value));
                break;
            case "db_type":
                b.dbType(asString(value));
                break;
            case "db_host":
                b.dbHost(asString(value));
                break;
            case "db_port":
                b.dbPort(asInt(name, value));
                break;
            case "db_name":
                b.dbName(asString(value));
                break;
            case "db_user":
                b.dbUser(asString(value));
                break;
            case "db_password":
                b.dbPassword(asString(value));
                break;
            case "pg_schema":
                b.pgSchema(asString(value));
                break;
                default:
                    break;
            }
        }
        return b.build();
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static int asInt(String name, Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short) {
            return ((Number) value).intValue();
        }
        if (value instanceof Number && ((Number) value).doubleValue() == Math.rint(((Number) value).doubleValue())) {
            return ((Number) value).intValue();
        }
        throw new IllegalArgumentException(name + " must be an integer, got " + value);
    }

    private static double asDouble(String name, Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof String) {
            return pyFloat((String) value);
        }
        throw new IllegalArgumentException(name + " must be a number, got " + value);
    }

    private static List<String> asStringList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Collection) {
            for (Object item : (Collection<?>) value) {
                out.add(String.valueOf(item));
            }
            return out;
        }
        throw new IllegalArgumentException("etcd_endpoints must be a string or a list, got " + value);
    }

    /**
     * Whether etcd endpoints are configured.
     *
     * @return true when at least one endpoint exists
     */
    public boolean etcdConfigured() {
        return !etcdEndpoints.isEmpty();
    }

    /**
     * Whether a Redis URL is configured.
     *
     * @return true for a non-empty URL
     */
    public boolean redisConfigured() {
        return !isEmpty(redisUrl);
    }

    /**
     * Whether more than one replica is deployed.
     *
     * @return true when deploy_replicas &gt; 1
     */
    public boolean multiReplica() {
        return deployReplicas > 1;
    }

    /**
     * New builder with Python defaults.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder initialized from this configuration (Python {@code dataclasses.replace}).
     *
     * @return the builder
     */
    public Builder toBuilder() {
        Builder b = new Builder();
        b.host = host;
        b.port = port;
        b.redisUrl = redisUrl;
        b.redisPassword = redisPassword;
        b.redisUsername = redisUsername;
        b.keyPrefix = keyPrefix;
        b.title = title;
        b.requestTimeoutSeconds = requestTimeoutSeconds;
        b.redisSocketConnectTimeoutSeconds = redisSocketConnectTimeoutSeconds;
        b.redisSocketTimeoutSeconds = redisSocketTimeoutSeconds;
        b.redisHealthCheckIntervalSeconds = redisHealthCheckIntervalSeconds;
        b.redisRetryAttempts = redisRetryAttempts;
        b.lockBackend = lockBackend;
        b.lockKeyPrefix = lockKeyPrefix;
        b.lockTtlSeconds = lockTtlSeconds;
        b.lockWaitSeconds = lockWaitSeconds;
        b.lockRenewRatio = lockRenewRatio;
        b.lockReleaseTimeoutSeconds = lockReleaseTimeoutSeconds;
        b.deployReplicas = deployReplicas;
        b.etcdEndpoints = etcdEndpoints;
        b.etcdUsername = etcdUsername;
        b.etcdPassword = etcdPassword;
        b.etcdCaCert = etcdCaCert;
        b.etcdCert = etcdCert;
        b.etcdKey = etcdKey;
        b.etcdConnectTimeoutSeconds = etcdConnectTimeoutSeconds;
        b.cacheBackend = cacheBackend;
        b.cacheKeyPrefix = cacheKeyPrefix;
        b.cacheDefaultTtlSeconds = cacheDefaultTtlSeconds;
        b.cacheMaxEntries = cacheMaxEntries;
        b.dbType = dbType;
        b.dbHost = dbHost;
        b.dbPort = dbPort;
        b.dbName = dbName;
        b.dbUser = dbUser;
        b.dbPassword = dbPassword;
        b.pgSchema = pgSchema;
        return b;
    }

    /**
     * Listen address. Python field {@code host}.
     *
     * @return the value
     */
    public String host() {
        return host;
    }

    /**
     * Listen port. Python field {@code port}.
     *
     * @return the value
     */
    public int port() {
        return port;
    }

    /**
     * Redis connection URL used for coordination. Python field {@code redis_url}.
     *
     * @return the value
     */
    public String redisUrl() {
        return redisUrl;
    }

    /**
     * Redis password (REDIS_PASSWORD). Python field {@code redis_password}.
     *
     * @return the value
     */
    public String redisPassword() {
        return redisPassword;
    }

    /**
     * Redis user (REDIS_USER). Python field {@code redis_username}.
     *
     * @return the value
     */
    public String redisUsername() {
        return redisUsername;
    }

    /**
     * Redis key namespace prefix. Python field {@code key_prefix}.
     *
     * @return the value
     */
    public String keyPrefix() {
        return keyPrefix;
    }

    /**
     * Service title (OpenAPI/logs). Python field {@code title}.
     *
     * @return the value
     */
    public String title() {
        return title;
    }

    /**
     * Request timeout in seconds; 0 sets no deadline. Python field {@code request_timeout_seconds}.
     *
     * @return the value
     */
    public double requestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    /**
     * Redis connect timeout in seconds; 0 disables it. Python field {@code redis_socket_connect_timeout_seconds}.
     *
     * @return the value
     */
    public double redisSocketConnectTimeoutSeconds() {
        return redisSocketConnectTimeoutSeconds;
    }

    /**
     * Redis command read/write socket timeout in seconds; 0 disables it. Python field
     * {@code redis_socket_timeout_seconds}.
     *
     * @return the value
     */
    public double redisSocketTimeoutSeconds() {
        return redisSocketTimeoutSeconds;
    }

    /**
     * Interval of the periodic PING keep-alive/health check of idle Redis connections; 0 disables it.
     * Python field {@code redis_health_check_interval_seconds}.
     *
     * @return the value
     */
    public int redisHealthCheckIntervalSeconds() {
        return redisHealthCheckIntervalSeconds;
    }

    /**
     * Command-level retries on Redis connection errors; 0 disables them. Python field {@code redis_retry_attempts}.
     *
     * @return the value
     */
    public int redisRetryAttempts() {
        return redisRetryAttempts;
    }

    /**
     * Lock backend: auto, etcd, redis or memory. Python field {@code lock_backend}.
     *
     * @return the value
     */
    public String lockBackend() {
        return lockBackend;
    }

    /**
     * Lock key prefix. Python field {@code lock_key_prefix}.
     *
     * @return the value
     */
    public String lockKeyPrefix() {
        return lockKeyPrefix;
    }

    /**
     * Lock TTL in seconds. Python field {@code lock_ttl_seconds}.
     *
     * @return the value
     */
    public double lockTtlSeconds() {
        return lockTtlSeconds;
    }

    /**
     * Lock wait in seconds. Python field {@code lock_wait_seconds}.
     *
     * @return the value
     */
    public double lockWaitSeconds() {
        return lockWaitSeconds;
    }

    /**
     * Lock renew ratio (0, 1]. Python field {@code lock_renew_ratio}.
     *
     * @return the value
     */
    public double lockRenewRatio() {
        return lockRenewRatio;
    }

    /**
     * Lock release timeout in seconds. Python field {@code lock_release_timeout_seconds}.
     *
     * @return the value
     */
    public double lockReleaseTimeoutSeconds() {
        return lockReleaseTimeoutSeconds;
    }

    /**
     * Number of deployed replicas. Python field {@code deploy_replicas}.
     *
     * @return the value
     */
    public int deployReplicas() {
        return deployReplicas;
    }

    /**
     * etcd endpoints. Python field {@code etcd_endpoints}.
     *
     * @return the value
     */
    public List<String> etcdEndpoints() {
        return etcdEndpoints;
    }

    /**
     * etcd user. Python field {@code etcd_username}.
     *
     * @return the value
     */
    public String etcdUsername() {
        return etcdUsername;
    }

    /**
     * etcd password. Python field {@code etcd_password}.
     *
     * @return the value
     */
    public String etcdPassword() {
        return etcdPassword;
    }

    /**
     * etcd CA certificate path. Python field {@code etcd_ca_cert}.
     *
     * @return the value
     */
    public String etcdCaCert() {
        return etcdCaCert;
    }

    /**
     * etcd client certificate path. Python field {@code etcd_cert}.
     *
     * @return the value
     */
    public String etcdCert() {
        return etcdCert;
    }

    /**
     * etcd client key path. Python field {@code etcd_key}.
     *
     * @return the value
     */
    public String etcdKey() {
        return etcdKey;
    }

    /**
     * etcd connect timeout in seconds. Python field {@code etcd_connect_timeout_seconds}.
     *
     * @return the value
     */
    public double etcdConnectTimeoutSeconds() {
        return etcdConnectTimeoutSeconds;
    }

    /**
     * Cache backend: memory, redis or none. Python field {@code cache_backend}.
     *
     * @return the value
     */
    public String cacheBackend() {
        return cacheBackend;
    }

    /**
     * Cache key prefix. Python field {@code cache_key_prefix}.
     *
     * @return the value
     */
    public String cacheKeyPrefix() {
        return cacheKeyPrefix;
    }

    /**
     * Default cache TTL in seconds. Python field {@code cache_default_ttl_seconds}.
     *
     * @return the value
     */
    public double cacheDefaultTtlSeconds() {
        return cacheDefaultTtlSeconds;
    }

    /**
     * Maximum memory-cache entries. Python field {@code cache_max_entries}.
     *
     * @return the value
     */
    public int cacheMaxEntries() {
        return cacheMaxEntries;
    }

    /**
     * Database type: mysql, mariadb, postgresql, sqlite or none. Python field {@code db_type}.
     *
     * @return the value
     */
    public String dbType() {
        return dbType;
    }

    /**
     * Database host. Python field {@code db_host}.
     *
     * @return the value
     */
    public String dbHost() {
        return dbHost;
    }

    /**
     * Database port. Python field {@code db_port}.
     *
     * @return the value
     */
    public int dbPort() {
        return dbPort;
    }

    /**
     * Database name (file path for sqlite). Python field {@code db_name}.
     *
     * @return the value
     */
    public String dbName() {
        return dbName;
    }

    /**
     * Database user. Python field {@code db_user}.
     *
     * @return the value
     */
    public String dbUser() {
        return dbUser;
    }

    /**
     * Database password. Python field {@code db_password}.
     *
     * @return the value
     */
    public String dbPassword() {
        return dbPassword;
    }

    /**
     * PostgreSQL schema. Python field {@code pg_schema}.
     *
     * @return the value
     */
    public String pgSchema() {
        return pgSchema;
    }
    /**
     * Parsed etcd endpoint (Python {@code EtcdEndpoint}).
     *
     * @param scheme http, https, grpc or grpcs
     * @param host host name (lower case)
     * @param port port
     * @since 2026-12-18
     */
    public record EtcdEndpoint(String scheme, String host, int port) {
        /**
         * Whether the scheme requires TLS.
         *
         * @return true for https/grpcs
         */
        public boolean tls() {
            return "https".equals(scheme) || "grpcs".equals(scheme);
        }
    }

    /**
     * Builder with the Python field defaults; {@link #build()} validates like
     * {@code __post_init__}.
     *
     * @since 2026-12-18
     */
    public static final class Builder {
        private String etcdEndpointsText;

        private String host = "0.0.0.0";

        private int port = 8090;

        private String redisUrl = "redis://localhost:6379/0";

        private String redisPassword = null;

        private String redisUsername = null;

        private String keyPrefix = "service";

        private String title = "service";

        private double requestTimeoutSeconds = 0.0;

        private double redisSocketConnectTimeoutSeconds = 3.0;

        private double redisSocketTimeoutSeconds = 5.0;

        private int redisHealthCheckIntervalSeconds = 30;

        private int redisRetryAttempts = 3;

        private String lockBackend = "auto";

        private String lockKeyPrefix = "service:lock";

        private double lockTtlSeconds = 30.0;

        private double lockWaitSeconds = 0.0;

        private double lockRenewRatio = 0.333;

        private double lockReleaseTimeoutSeconds = 3.0;

        private int deployReplicas = 1;

        private List<String> etcdEndpoints = List.of();

        private String etcdUsername = null;

        private String etcdPassword = null;

        private String etcdCaCert = null;

        private String etcdCert = null;

        private String etcdKey = null;

        private double etcdConnectTimeoutSeconds = 5.0;

        private String cacheBackend = "memory";

        private String cacheKeyPrefix = "service:cache";

        private double cacheDefaultTtlSeconds = 300.0;

        private int cacheMaxEntries = 1000;

        private String dbType = "none";

        private String dbHost = null;

        private int dbPort = 3306;

        private String dbName = null;

        private String dbUser = null;

        private String dbPassword = null;

        private String pgSchema = "public";
        private Builder() {
        }

        /**
         * Sets {@code host}.
         *
         * @param value the value
         * @return this
         */
        public Builder host(String value) {
            this.host = value;
            return this;
        }

        /**
         * Sets {@code port}.
         *
         * @param value the value
         * @return this
         */
        public Builder port(int value) {
            this.port = value;
            return this;
        }

        /**
         * Sets {@code redis_url}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisUrl(String value) {
            this.redisUrl = value;
            return this;
        }

        /**
         * Sets {@code redis_password}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisPassword(String value) {
            this.redisPassword = value;
            return this;
        }

        /**
         * Sets {@code redis_username}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisUsername(String value) {
            this.redisUsername = value;
            return this;
        }

        /**
         * Sets {@code key_prefix}.
         *
         * @param value the value
         * @return this
         */
        public Builder keyPrefix(String value) {
            this.keyPrefix = value;
            return this;
        }

        /**
         * Sets {@code title}.
         *
         * @param value the value
         * @return this
         */
        public Builder title(String value) {
            this.title = value;
            return this;
        }

        /**
         * Sets {@code request_timeout_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder requestTimeoutSeconds(double value) {
            this.requestTimeoutSeconds = value;
            return this;
        }

        /**
         * Sets {@code redis_socket_connect_timeout_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisSocketConnectTimeoutSeconds(double value) {
            this.redisSocketConnectTimeoutSeconds = value;
            return this;
        }

        /**
         * Sets {@code redis_socket_timeout_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisSocketTimeoutSeconds(double value) {
            this.redisSocketTimeoutSeconds = value;
            return this;
        }

        /**
         * Sets {@code redis_health_check_interval_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisHealthCheckIntervalSeconds(int value) {
            this.redisHealthCheckIntervalSeconds = value;
            return this;
        }

        /**
         * Sets {@code redis_retry_attempts}.
         *
         * @param value the value
         * @return this
         */
        public Builder redisRetryAttempts(int value) {
            this.redisRetryAttempts = value;
            return this;
        }

        /**
         * Sets {@code lock_backend}.
         *
         * @param value the value
         * @return this
         */
        public Builder lockBackend(String value) {
            this.lockBackend = value;
            return this;
        }

        /**
         * Sets {@code lock_key_prefix}.
         *
         * @param value the value
         * @return this
         */
        public Builder lockKeyPrefix(String value) {
            this.lockKeyPrefix = value;
            return this;
        }

        /**
         * Sets {@code lock_ttl_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder lockTtlSeconds(double value) {
            this.lockTtlSeconds = value;
            return this;
        }

        /**
         * Sets {@code lock_wait_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder lockWaitSeconds(double value) {
            this.lockWaitSeconds = value;
            return this;
        }

        /**
         * Sets {@code lock_renew_ratio}.
         *
         * @param value the value
         * @return this
         */
        public Builder lockRenewRatio(double value) {
            this.lockRenewRatio = value;
            return this;
        }

        /**
         * Sets {@code lock_release_timeout_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder lockReleaseTimeoutSeconds(double value) {
            this.lockReleaseTimeoutSeconds = value;
            return this;
        }

        /**
         * Sets {@code deploy_replicas}.
         *
         * @param value the value
         * @return this
         */
        public Builder deployReplicas(int value) {
            this.deployReplicas = value;
            return this;
        }

        /**
         * Sets the etcd endpoints; blank entries are dropped.
         *
         * @param value endpoints
         * @return this
         */
        public Builder etcdEndpoints(List<String> value) {
            this.etcdEndpoints = value == null ? null : new ArrayList<>(value);
            this.etcdEndpointsText = null;
            return this;
        }

        /**
         * Sets the etcd endpoints from comma-separated text (Python accepts a str here).
         *
         * @param value comma-separated endpoints
         * @return this
         */
        public Builder etcdEndpoints(String value) {
            this.etcdEndpointsText = value;
            this.etcdEndpoints = null;
            return this;
        }

        /**
         * Sets {@code etcd_username}.
         *
         * @param value the value
         * @return this
         */
        public Builder etcdUsername(String value) {
            this.etcdUsername = value;
            return this;
        }

        /**
         * Sets {@code etcd_password}.
         *
         * @param value the value
         * @return this
         */
        public Builder etcdPassword(String value) {
            this.etcdPassword = value;
            return this;
        }

        /**
         * Sets {@code etcd_ca_cert}.
         *
         * @param value the value
         * @return this
         */
        public Builder etcdCaCert(String value) {
            this.etcdCaCert = value;
            return this;
        }

        /**
         * Sets {@code etcd_cert}.
         *
         * @param value the value
         * @return this
         */
        public Builder etcdCert(String value) {
            this.etcdCert = value;
            return this;
        }

        /**
         * Sets {@code etcd_key}.
         *
         * @param value the value
         * @return this
         */
        public Builder etcdKey(String value) {
            this.etcdKey = value;
            return this;
        }

        /**
         * Sets {@code etcd_connect_timeout_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder etcdConnectTimeoutSeconds(double value) {
            this.etcdConnectTimeoutSeconds = value;
            return this;
        }

        /**
         * Sets {@code cache_backend}.
         *
         * @param value the value
         * @return this
         */
        public Builder cacheBackend(String value) {
            this.cacheBackend = value;
            return this;
        }

        /**
         * Sets {@code cache_key_prefix}.
         *
         * @param value the value
         * @return this
         */
        public Builder cacheKeyPrefix(String value) {
            this.cacheKeyPrefix = value;
            return this;
        }

        /**
         * Sets {@code cache_default_ttl_seconds}.
         *
         * @param value the value
         * @return this
         */
        public Builder cacheDefaultTtlSeconds(double value) {
            this.cacheDefaultTtlSeconds = value;
            return this;
        }

        /**
         * Sets {@code cache_max_entries}.
         *
         * @param value the value
         * @return this
         */
        public Builder cacheMaxEntries(int value) {
            this.cacheMaxEntries = value;
            return this;
        }

        /**
         * Sets {@code db_type}.
         *
         * @param value the value
         * @return this
         */
        public Builder dbType(String value) {
            this.dbType = value;
            return this;
        }

        /**
         * Sets {@code db_host}.
         *
         * @param value the value
         * @return this
         */
        public Builder dbHost(String value) {
            this.dbHost = value;
            return this;
        }

        /**
         * Sets {@code db_port}.
         *
         * @param value the value
         * @return this
         */
        public Builder dbPort(int value) {
            this.dbPort = value;
            return this;
        }

        /**
         * Sets {@code db_name}.
         *
         * @param value the value
         * @return this
         */
        public Builder dbName(String value) {
            this.dbName = value;
            return this;
        }

        /**
         * Sets {@code db_user}.
         *
         * @param value the value
         * @return this
         */
        public Builder dbUser(String value) {
            this.dbUser = value;
            return this;
        }

        /**
         * Sets {@code db_password}.
         *
         * @param value the value
         * @return this
         */
        public Builder dbPassword(String value) {
            this.dbPassword = value;
            return this;
        }

        /**
         * Sets {@code pg_schema}.
         *
         * @param value the value
         * @return this
         */
        public Builder pgSchema(String value) {
            this.pgSchema = value;
            return this;
        }
        /**
         * Validates and builds the configuration.
         *
         * @return the configuration
         * @throws IllegalArgumentException for invalid values (Python ValueError message)
         */
        public ServiceConfig build() {
            return new ServiceConfig(this);
        }
    }
}
