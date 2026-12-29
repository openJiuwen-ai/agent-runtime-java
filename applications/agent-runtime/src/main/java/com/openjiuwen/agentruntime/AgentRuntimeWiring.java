/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.time.Clock;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.MySQLHandler;
import com.openjiuwen.runtime.foundation.db.PostgreSQLHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.Utils;
import com.openjiuwen.runtime.service.Bootstrap;
import com.openjiuwen.runtime.service.ServiceConfig;

/**
 * Port of agent_runtime/main.py (build_resources: shared Redis client and DB handler) plus the
 * openjiuwen_runtime/service/bootstrap.py build_db_handler it calls.
 *
 * <p>Spring wiring of the shared physical resources and configuration objects of the single agent-runtime
 * process:
 * <ul>
 * <li>{@link ServiceConfig} ({@code OPENJIUWEN_SERVICE_*}) and {@link AgentRuntimeConfig}
 * ({@code AGENT_RUNTIME_*}), both read from the Spring {@link Environment} (same names and defaults as
 * Python);</li>
 * <li>{@link Clock} (UTC) for every time-dependent component;</li>
 * <li>{@link LettuceConnectionFactory} + {@link StringRedisTemplate}: the coordination Redis
 * ({@code OPENJIUWEN_SERVICE_REDIS_URL}, single instance / unix / cluster; local mode: the in-process
 * {@link LocalRedisServer});</li>
 * <li>{@link DbHandler}: server mode builds MySQL/PostgreSQL/SQLite from {@code OPENJIUWEN_SERVICE_DB_*} (a
 * server without a DB fails startup); local mode uses the SQLite file {@code AGENT_RUNTIME_SQLITE_PATH}
 * (default {@code ./agent_runtime_local.db}; a file because {@code :memory:} loses tables under a connection
 * pool).</li>
 * </ul>
 * The DB handler is returned <b>unconnected</b> (Python {@code build_db_handler}: "without opening a
 * connection"); the lifecycle owner (the orchestrator system context, see main.py) calls
 * {@code initDatabase()/connect()} on start and {@code disconnect()} on stop. The Kubernetes / subprocess pod
 * client of build_resources is wired by the resource manager.
 *
 * <p>Also registers the business error code HTTP statuses at startup (Python does it at import of main.py).
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class AgentRuntimeWiring {
    /** Default SQLite file of local mode. */
    public static final String DEFAULT_LOCAL_SQLITE_PATH = "./agent_runtime_local.db";

    /**
     * Creates the configuration, registers the business error codes and switches the shared config-contract
     * validation error to {@link InvalidParams} (both idempotent). Python does the latter as an import side effect
     * of agent_runtime.containers/mounts/container_spec, which main.py imports before serving; without it, code
     * that calls the foundation config_contract directly would raise the generic contract error instead of the
     * 400 VALIDATION error.
     */
    public AgentRuntimeWiring() {
        Errors.registerCodes();
        Containers.installErrorFactory();
    }

    /**
     * Framework configuration ({@code ServiceConfig.from_env()}).
     *
     * @param environment Spring environment
     * @return the configuration
     */
    @Bean
    public ServiceConfig serviceConfig(Environment environment) {
        return ServiceConfig.fromEnv(environment::getProperty);
    }

    /**
     * Service configuration ({@code AgentRuntimeConfig.from_env()}).
     *
     * @param environment Spring environment
     * @return the configuration
     */
    @Bean
    public AgentRuntimeConfig agentRuntimeConfig(Environment environment) {
        return AgentRuntimeConfig.fromEnv(environment::getProperty);
    }

    /**
     * Process clock (UTC).
     *
     * @return the clock
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * In-process Redis of local mode (Python {@code FakeRedis()} in {@code build_resources}); only registered when
     * {@code AGENT_RUNTIME_MODE=local}. Stopped by the container after the connection factory that uses it.
     *
     * @return the running server
     */
    @Bean(destroyMethod = "close")
    @Conditional(LocalRedisServer.LocalModeCondition.class)
    public LocalRedisServer localRedisServer() {
        return LocalRedisServer.start();
    }

    /**
     * Coordination Redis connection factory (started and stopped by the Spring lifecycle). Local mode connects to
     * the in-process server and ignores {@code OPENJIUWEN_SERVICE_REDIS_URL} (same as Python's fakeredis).
     *
     * @param settings framework configuration
     * @param localRedis in-process Redis, present only in local mode
     * @return the factory
     * @throws IllegalStateException when Redis is disabled ({@code none}/{@code disabled}/empty URL)
     */
    @Bean
    public LettuceConnectionFactory redisConnectionFactory(ServiceConfig settings,
        ObjectProvider<LocalRedisServer> localRedis) {
        LocalRedisServer local = localRedis.getIfAvailable();
        if (local != null) {
            return local.connectionFactory();
        }
        return Bootstrap.buildRedisClient(settings).orElseThrow(() -> new IllegalStateException(
            "agent-runtime requires Redis (OPENJIUWEN_SERVICE_REDIS_URL is disabled)"));
    }

    /**
     * String Redis template over the coordination Redis.
     *
     * @param connectionFactory connection factory
     * @return the template
     */
    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }

    /**
     * Shared DB handler (unconnected).
     *
     * @param settings framework configuration
     * @param arc service configuration
     * @param environment Spring environment (AGENT_RUNTIME_SQLITE_PATH)
     * @return the handler
     * @throws IllegalStateException in server mode without a DB
     * @throws IllegalArgumentException for an unsupported db_type
     */
    @Bean
    public DbHandler dbHandler(ServiceConfig settings, AgentRuntimeConfig arc, Environment environment) {
        if ("local".equals(arc.mode())) {
            return new SQLiteHandler(environment.getProperty("AGENT_RUNTIME_SQLITE_PATH", DEFAULT_LOCAL_SQLITE_PATH));
        }
        return buildDbHandler(settings).orElseThrow(() -> new IllegalStateException(
            "agent-runtime server mode requires a DB (OPENJIUWEN_SERVICE_DB_TYPE=mysql|postgresql)"));
    }

    /**
     * Port of {@code build_db_handler}: builds a foundation DB handler without opening a connection.
     *
     * @param cfg framework configuration
     * @return the handler, empty when db_type is {@code none} (the only caller turns it into the server-mode
     *     error)
     * @throws IllegalArgumentException for an unsupported db_type
     */
    static Optional<DbHandler> buildDbHandler(ServiceConfig cfg) {
        String dbType = cfg.dbType();
        if ("none".equals(dbType)) {
            return Optional.empty();
        }
        if (Utils.isSqlite(dbType)) {
            return Optional.of(new SQLiteHandler(isEmpty(cfg.dbName()) ? ":memory:" : cfg.dbName()));
        }
        if (Utils.isMysql(dbType)) {
            return Optional.of(
                new MySQLHandler(cfg.dbHost(), cfg.dbPort(), cfg.dbName(), cfg.dbUser(), cfg.dbPassword()));
        }
        if (Utils.isPostgresql(dbType)) {
            return Optional.of(new PostgreSQLHandler(new PostgreSQLHandler.Params(
                isEmpty(cfg.dbHost()) ? "127.0.0.1" : cfg.dbHost(),
                cfg.dbPort(),
                orEmpty(cfg.dbName()),
                isEmpty(cfg.pgSchema()) ? "public" : cfg.pgSchema(),
                orEmpty(cfg.dbUser()),
                orEmpty(cfg.dbPassword()))));
        }
        throw new IllegalArgumentException("unsupported db_type=" + com.openjiuwen.runtime.foundation.configcontract
            .PyCompat.repr(dbType) + "; expected mysql|postgresql|sqlite|none");
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
