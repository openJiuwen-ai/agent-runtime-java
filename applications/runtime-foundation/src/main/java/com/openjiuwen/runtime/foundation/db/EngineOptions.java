/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Port of foundation/db/engine_options.py.
 *
 * <p>Connection pool parameters of the database engine (overridable through environment variables). The SQLAlchemy
 * pool maps to HikariCP in {@link SQLAlchemyHandler}: {@code pool_size} = minimum idle, {@code pool_size +
 * max_overflow} = maximum pool size, {@code pool_timeout} = connection timeout, {@code pool_recycle} = max lifetime,
 * {@code pool_pre_ping} = Hikari's validation on borrow.
 *
 * <p>Environment lookups take an explicit lookup function (default {@link System#getenv(String)}) so tests can
 * control them.
 *
 * @since 2026-12-18
 */
public final class EngineOptions {
    /** Recycle pooled connections periodically; must be below MySQL wait_timeout / proxy idle timeouts. */
    public static final int DEFAULT_POOL_RECYCLE_SECONDS = 1800;

    /** Default pool size (RUNTIME_DB_POOL_SIZE / DB_POOL_SIZE). */
    public static final int DEFAULT_POOL_SIZE = 2;

    /** Default max overflow (RUNTIME_DB_MAX_OVERFLOW / DB_MAX_OVERFLOW). */
    public static final int DEFAULT_MAX_OVERFLOW = 20;

    /** Default pool timeout in seconds (RUNTIME_DB_POOL_TIMEOUT / DB_POOL_TIMEOUT). */
    public static final int DEFAULT_POOL_TIMEOUT = 30;

    /**
     * Connect timeout in seconds: guards against connects hanging forever on a network black hole (the MySQL
     * driver has no limit by default); also used as the PostgreSQL connect timeout (tightened from 60s to match
     * MySQL). Override with RUNTIME_DB_CONNECT_TIMEOUT / DB_CONNECT_TIMEOUT.
     */
    public static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 5;

    /**
     * Per-statement timeout in seconds for PostgreSQL (no limit by default, so slow queries / network black holes
     * could hang forever). 30s is far above any legal query of this framework and below the request deadline.
     * Override with RUNTIME_DB_COMMAND_TIMEOUT / DB_COMMAND_TIMEOUT.
     */
    public static final int DEFAULT_COMMAND_TIMEOUT_SECONDS = 30;

    private EngineOptions() {
    }

    private static int intEnv(UnaryOperator<String> env, int defaultValue, String... names) {
        for (String name : names) {
            String raw = env.apply(name);
            String text = raw == null ? "" : raw.strip();
            if (text.isEmpty()) {
                continue;
            }
            try {
                return Math.max(1, Integer.parseInt(text));
            } catch (NumberFormatException ignored) {
                // Python skips unparsable values and tries the next name.
                continue;
            }
        }
        return defaultValue;
    }

    /**
     * Pool size from the process environment.
     *
     * @return pool size
     */
    public static int getPoolSize() {
        return getPoolSize(System::getenv);
    }

    /**
     * Pool size.
     *
     * @param env environment lookup
     * @return pool size
     */
    public static int getPoolSize(UnaryOperator<String> env) {
        return intEnv(env, DEFAULT_POOL_SIZE, "RUNTIME_DB_POOL_SIZE", "DB_POOL_SIZE");
    }

    /**
     * Max overflow from the process environment.
     *
     * @return max overflow
     */
    public static int getMaxOverflow() {
        return getMaxOverflow(System::getenv);
    }

    /**
     * Max overflow.
     *
     * @param env environment lookup
     * @return max overflow
     */
    public static int getMaxOverflow(UnaryOperator<String> env) {
        return intEnv(env, DEFAULT_MAX_OVERFLOW, "RUNTIME_DB_MAX_OVERFLOW", "DB_MAX_OVERFLOW");
    }

    /**
     * Pool timeout from the process environment.
     *
     * @return pool timeout in seconds
     */
    public static int getPoolTimeout() {
        return getPoolTimeout(System::getenv);
    }

    /**
     * Pool timeout.
     *
     * @param env environment lookup
     * @return pool timeout in seconds
     */
    public static int getPoolTimeout(UnaryOperator<String> env) {
        return intEnv(env, DEFAULT_POOL_TIMEOUT, "RUNTIME_DB_POOL_TIMEOUT", "DB_POOL_TIMEOUT");
    }

    /**
     * Connect timeout from the process environment.
     *
     * @return connect timeout in seconds
     */
    public static int getConnectTimeout() {
        return getConnectTimeout(System::getenv);
    }

    /**
     * Connect timeout.
     *
     * @param env environment lookup
     * @return connect timeout in seconds
     */
    public static int getConnectTimeout(UnaryOperator<String> env) {
        return intEnv(env, DEFAULT_CONNECT_TIMEOUT_SECONDS, "RUNTIME_DB_CONNECT_TIMEOUT", "DB_CONNECT_TIMEOUT");
    }

    /**
     * Command timeout from the process environment.
     *
     * @return command timeout in seconds
     */
    public static int getCommandTimeout() {
        return getCommandTimeout(System::getenv);
    }

    /**
     * Command timeout.
     *
     * @param env environment lookup
     * @return command timeout in seconds
     */
    public static int getCommandTimeout(UnaryOperator<String> env) {
        return intEnv(env, DEFAULT_COMMAND_TIMEOUT_SECONDS, "RUNTIME_DB_COMMAND_TIMEOUT", "DB_COMMAND_TIMEOUT");
    }

    /**
     * Builds the common engine/pool parameters (Python {@code build_async_engine_kwargs}).
     *
     * @param connectArgs driver connect arguments (null = empty)
     * @param echo SQL echo flag
     * @param env environment lookup
     * @return engine kwargs: echo, connect_args, pool_pre_ping, pool_recycle, pool_size, max_overflow, pool_timeout
     */
    public static Map<String, Object> buildAsyncEngineKwargs(Map<String, Object> connectArgs, boolean echo,
            UnaryOperator<String> env) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("echo", echo);
        out.put("connect_args", connectArgs == null ? new LinkedHashMap<String, Object>() : connectArgs);
        out.put("pool_pre_ping", true);
        out.put("pool_recycle", DEFAULT_POOL_RECYCLE_SECONDS);
        out.put("pool_size", getPoolSize(env));
        out.put("max_overflow", getMaxOverflow(env));
        out.put("pool_timeout", getPoolTimeout(env));
        return out;
    }
}
