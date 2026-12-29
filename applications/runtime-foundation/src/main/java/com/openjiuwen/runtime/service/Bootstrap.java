/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSocketConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions;

/**
 * Port of the Redis/config parts of service/bootstrap.py (service resource construction). The
 * builders only construct resources; starting them is left to the Spring lifecycle (a
 * {@link LettuceConnectionFactory} registered as a bean starts with the context), which replaces
 * the Python {@code SystemContext} start/stop orchestration.
 *
 * @since 2026-12-18
 */
public final class Bootstrap {
    private static final int DEFAULT_REDIS_PORT = 6379;

    private static final Set<String> DISABLED_URLS = Set.of("none", "disabled");

    private Bootstrap() {
    }

    /**
     * Port of {@code coerce_config} for mappings (keys are Python field names; others ignored).
     *
     * @param settings mapping, {@code null} reads the environment
     * @return the configuration
     */
    public static ServiceConfig coerceConfig(Map<String, ?> settings) {
        if (settings == null) {
            return ServiceConfig.fromEnv();
        }
        return ServiceConfig.fromMap(settings);
    }

    /**
     * Whether a database should be bootstrapped.
     *
     * @param settings configuration
     * @return true unless db_type is {@code none}
     */
    public static boolean shouldBootstrapDb(ServiceConfig settings) {
        return !"none".equals(settings.dbType());
    }

    /**
     * Whether Redis should be bootstrapped.
     *
     * @param settings configuration
     * @return true for a non-empty URL other than {@code none}/{@code disabled}
     */
    public static boolean shouldBootstrapRedis(ServiceConfig settings) {
        String url = settings.redisUrl();
        return url != null && !url.isEmpty() && !DISABLED_URLS.contains(url.toLowerCase(Locale.ROOT));
    }

    /**
     * Builds a Redis connection factory from the configured URL without connecting or pinging.
     *
     * <p>Network fallbacks (defaults from {@link ServiceConfig}, 0 disables an item):
     * <ul>
     * <li>socket connect timeout / socket timeout: upper bounds for connecting and for commands, so
     * a half-open TCP connection or a black hole cannot hang a call forever;</li>
     * <li>health check interval: idle connections are probed so half-open ones are found before
     * use (Lettuce: TCP keep-alive plus PING before activating a connection);</li>
     * <li>retry: connection-level errors are absorbed by reconnecting (Lettuce: auto-reconnect with
     * commands buffered while disconnected; with 0 attempts commands are rejected while
     * disconnected).</li>
     * </ul>
     *
     * <p>The URL scheme selects the client shape:
     * <ul>
     * <li>{@code redis://} / {@code rediss://}: single instance (TLS for rediss);</li>
     * <li>{@code unix://}: Unix domain socket;</li>
     * <li>{@code redis+cluster://} / {@code rediss+cluster://}: Redis Cluster. One seed node is
     * enough, the topology is discovered through CLUSTER SLOTS. Cluster mode only has db 0, so a URL
     * selecting a db is a configuration error and fails fast. Same-slot requirements of multi-key
     * scripts are guaranteed by hash tags in each module's key prefix (for example
     * {@code {session_manager}:}), not by this builder.</li>
     * </ul>
     * URL credentials win over {@code REDIS_USER}/{@code REDIS_PASSWORD} (redis-py {@code from_url}
     * semantics).
     *
     * @param settings configuration
     * @return the unstarted factory, empty when Redis is not configured
     * @throws RedisUnavailable when the client cannot be created
     */
    public static Optional<LettuceConnectionFactory> buildRedisClient(ServiceConfig settings) {
        if (!shouldBootstrapRedis(settings)) {
            return Optional.empty();
        }
        try {
            String url = settings.redisUrl();
            String lowered = url.toLowerCase(Locale.ROOT);
            if (lowered.startsWith("redis+cluster://") || lowered.startsWith("rediss+cluster://")) {
                return Optional.of(buildRedisClusterClient(url, settings));
            }
            return Optional.of(buildStandaloneClient(url, settings));
        } catch (IllegalArgumentException | FrameworkError ex) {
            // Python wraps every construction failure: except Exception -> RedisUnavailable.
            throw new RedisUnavailable("cannot create Redis client: " + ex.getMessage(), ex);
        }
    }

    /**
     * Same as {@link #buildRedisClient(ServiceConfig)} for a configuration mapping.
     *
     * @param settings mapping keyed by Python field names
     * @return the unstarted factory, empty when Redis is not configured
     */
    public static Optional<LettuceConnectionFactory> buildRedisClient(Map<String, ?> settings) {
        return buildRedisClient(coerceConfig(settings));
    }

    /**
     * Alias of {@link #buildRedisClient(ServiceConfig)} (Python {@code build_redis_handler}).
     *
     * @param settings configuration
     * @return the unstarted factory, empty when Redis is not configured
     */
    public static Optional<LettuceConnectionFactory> buildRedisHandler(ServiceConfig settings) {
        return buildRedisClient(settings);
    }

    /**
     * Convenience: a {@link StringRedisTemplate} over a factory.
     *
     * @param factory connection factory
     * @return the template (initialized)
     */
    public static StringRedisTemplate buildStringRedisTemplate(LettuceConnectionFactory factory) {
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    /**
     * {@code redis+cluster://} to a cluster client (scheme normalization + fail fast on a db).
     *
     * @param url cluster URL
     * @param settings configuration supplying credentials and timeouts
     * @return the unstarted factory
     * @throws RedisUnavailable when the URL selects a db other than 0
     */
    public static LettuceConnectionFactory buildRedisClusterClient(String url, ServiceConfig settings) {
        String normalized = url.replaceFirst("\\+cluster", "");
        ParsedRedisUrl parsed = parseRedisUrl(normalized);
        String dbPath = stripSlashes(parsed.path());
        String dbQuery = parsed.query().getOrDefault("db", "0");
        if (!(dbPath.isEmpty() || "0".equals(dbPath)) || !"0".equals(dbQuery)) {
            throw new RedisUnavailable(
                "redis cluster URL must not select a db (cluster mode has only db 0): " + url);
        }
        RedisClusterConfiguration cluster = new RedisClusterConfiguration(
            List.of(parsed.host() + ":" + parsed.port()));
        resolveUsername(parsed, settings).ifPresent(cluster::setUsername);
        resolvePassword(parsed, settings).ifPresent(pw -> cluster.setPassword(RedisPassword.of(pw)));

        ClusterClientOptions.Builder options = ClusterClientOptions.builder()
            .topologyRefreshOptions(ClusterTopologyRefreshOptions.builder()
                .enableAllAdaptiveRefreshTriggers()
                .build());
        applyClientOptions(options, settings);
        LettuceClientConfiguration.LettuceClientConfigurationBuilder client = LettuceClientConfiguration.builder()
            .clientOptions(options.build());
        applyClientConfiguration(client, settings, parsed.tls());
        return new LettuceConnectionFactory(cluster, client.build());
    }

    private static LettuceConnectionFactory buildStandaloneClient(String url, ServiceConfig settings) {
        ParsedRedisUrl parsed = parseRedisUrl(url);
        ClientOptions.Builder options = ClientOptions.builder();
        applyClientOptions(options, settings);
        LettuceClientConfiguration.LettuceClientConfigurationBuilder client = LettuceClientConfiguration.builder()
            .clientOptions(options.build());
        applyClientConfiguration(client, settings, parsed.tls());
        int database = selectedDb(parsed);
        if ("unix".equals(parsed.scheme())) {
            RedisSocketConfiguration socket = new RedisSocketConfiguration(parsed.path());
            socket.setDatabase(database);
            resolveUsername(parsed, settings).ifPresent(socket::setUsername);
            resolvePassword(parsed, settings).ifPresent(pw -> socket.setPassword(RedisPassword.of(pw)));
            return new LettuceConnectionFactory(socket, client.build());
        }
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(parsed.host(), parsed.port());
        standalone.setDatabase(database);
        resolveUsername(parsed, settings).ifPresent(standalone::setUsername);
        resolvePassword(parsed, settings).ifPresent(pw -> standalone.setPassword(RedisPassword.of(pw)));
        return new LettuceConnectionFactory(standalone, client.build());
    }

    private static int selectedDb(ParsedRedisUrl parsed) {
        String dbQuery = parsed.query().get("db");
        if (dbQuery != null) {
            return Integer.parseInt(dbQuery.strip());
        }
        if ("unix".equals(parsed.scheme())) {
            return 0;
        }
        String path = stripSlashes(parsed.path());
        return path.isEmpty() ? 0 : Integer.parseInt(path);
    }

    private static void applyClientOptions(ClientOptions.Builder options, ServiceConfig settings) {
        SocketOptions.Builder socket = SocketOptions.builder();
        if (settings.redisSocketConnectTimeoutSeconds() > 0) {
            socket.connectTimeout(seconds(settings.redisSocketConnectTimeoutSeconds()));
        }
        if (settings.redisHealthCheckIntervalSeconds() > 0) {
            socket.keepAlive(SocketOptions.KeepAliveOptions.builder()
                .enable()
                .idle(Duration.ofSeconds(settings.redisHealthCheckIntervalSeconds()))
                .build());
        }
        options.pingBeforeActivateConnection(settings.redisHealthCheckIntervalSeconds() > 0);
        options.socketOptions(socket.build());
        options.autoReconnect(true);
        if (settings.redisRetryAttempts() > 0) {
            options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.ACCEPT_COMMANDS);
        } else {
            options.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
        }
    }

    private static void applyClientConfiguration(
        LettuceClientConfiguration.LettuceClientConfigurationBuilder client, ServiceConfig settings, boolean tls) {
        if (settings.redisSocketTimeoutSeconds() > 0) {
            client.commandTimeout(seconds(settings.redisSocketTimeoutSeconds()));
        }
        if (tls) {
            client.useSsl();
        }
    }

    private static Duration seconds(double value) {
        return Duration.ofNanos(Math.round(value * 1_000_000_000L));
    }

    private static Optional<String> resolveUsername(ParsedRedisUrl parsed, ServiceConfig settings) {
        if (parsed.username() != null && !parsed.username().isEmpty()) {
            return Optional.of(parsed.username());
        }
        String configured = settings.redisUsername();
        return configured == null || configured.isEmpty() ? Optional.empty() : Optional.of(configured);
    }

    private static Optional<String> resolvePassword(ParsedRedisUrl parsed, ServiceConfig settings) {
        if (parsed.password() != null && !parsed.password().isEmpty()) {
            return Optional.of(parsed.password());
        }
        String configured = settings.redisPassword();
        return configured == null || configured.isEmpty() ? Optional.empty() : Optional.of(configured);
    }

    private static String stripSlashes(String value) {
        String out = value == null ? "" : value;
        while (out.startsWith("/")) {
            out = out.substring(1);
        }
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    /**
     * Parses a {@code redis://}, {@code rediss://} or {@code unix://} URL like redis-py
     * {@code parse_url}.
     *
     * @param url the URL
     * @return the parsed parts
     * @throws IllegalArgumentException for an unsupported scheme or malformed URL
     */
    static ParsedRedisUrl parseRedisUrl(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("invalid Redis URL: " + ex.getMessage(), ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!Set.of("redis", "rediss", "unix").contains(scheme)) {
            throw new IllegalArgumentException(
                "Redis URL must specify one of the following schemes (redis://, rediss://, unix://)");
        }
        String username = null;
        String password = null;
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null) {
            int colon = userInfo.indexOf(':');
            username = decode(colon < 0 ? userInfo : userInfo.substring(0, colon));
            password = colon < 0 ? null : decode(userInfo.substring(colon + 1));
        }
        Map<String, String> query = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) {
            for (String part : uri.getRawQuery().split("&")) {
                if (part.isEmpty()) {
                    continue;
                }
                int eq = part.indexOf('=');
                String key = decode(eq < 0 ? part : part.substring(0, eq));
                String value = eq < 0 ? "" : decode(part.substring(eq + 1));
                if (!value.isEmpty()) {
                    query.put(key, value);
                }
            }
        }
        String host = uri.getHost() == null ? "localhost" : uri.getHost();
        int port = uri.getPort() < 0 ? DEFAULT_REDIS_PORT : uri.getPort();
        String path = uri.getPath() == null ? "" : uri.getPath();
        return new ParsedRedisUrl(scheme, host, port, path, username, password, query);
    }

    private static String decode(String value) {
        // Python urllib.parse.unquote keeps '+' literal; URLDecoder would turn it into a space.
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /**
     * Parts of a Redis URL.
     *
     * @param scheme redis, rediss or unix
     * @param host host (localhost when absent)
     * @param port port (6379 when absent)
     * @param path URL path (db for redis/rediss, socket path for unix)
     * @param username URL user or {@code null}
     * @param password URL password or {@code null}
     * @param query non-empty query parameters
     * @since 2026-12-18
     */
    record ParsedRedisUrl(
        String scheme, String host, int port, String path, String username, String password,
        Map<String, String> query) {

        boolean tls() {
            return "rediss".equals(scheme);
        }
    }
}
