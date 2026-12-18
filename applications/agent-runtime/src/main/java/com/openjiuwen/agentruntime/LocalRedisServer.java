/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import com.github.fppt.jedismock.RedisServer;

/**
 * Port of the local-mode branch of agent_runtime/main.py {@code build_resources}
 * ({@code redis_client = FakeRedis()}).
 *
 * <p>Python local mode ({@code AGENT_RUNTIME_MODE=local}) runs an in-process {@code fakeredis} instance and ignores
 * {@code OPENJIUWEN_SERVICE_REDIS_URL}. The Java port has no in-process Redis client emulation, so local mode
 * starts an in-process <a href="https://github.com/fppt/jedis-mock">jedis-mock</a> server (code repository,
 * supports Lua scripting and WATCH/MULTI) on a free loopback port inside the JVM and points the Lettuce
 * connection at it. Nothing listens outside the loopback interface, and the data lives only as long as the
 * process (the same as fakeredis). Development and debugging only.
 *
 * @since 2026-12-18
 */
public final class LocalRedisServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LocalRedisServer.class);

    private final RedisServer server;

    private final String host;

    private final int port;

    private LocalRedisServer(RedisServer server) {
        this.server = server;
        // Captured once: jedis-mock only answers getHost/getBindPort while running
        this.host = server.getHost();
        this.port = server.getBindPort();
    }

    /**
     * Starts an in-process Redis server on a free loopback port.
     *
     * @return the running server
     * @throws UncheckedIOException when the server socket cannot be opened
     */
    public static LocalRedisServer start() {
        try {
            RedisServer server = RedisServer.newRedisServer(0, InetAddress.getLoopbackAddress()).start();
            LocalRedisServer local = new LocalRedisServer(server);
            LOG.info("local mode: in-process Redis (jedis-mock) listening on {}:{}; "
                + "OPENJIUWEN_SERVICE_REDIS_URL is ignored", local.host(), local.port());
            return local;
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot start the local-mode in-process Redis server", exc);
        }
    }

    /**
     * Host the server listens on (loopback).
     *
     * @return host address
     */
    public String host() {
        return host;
    }

    /**
     * Port the server listens on.
     *
     * @return bound port
     */
    public int port() {
        return port;
    }

    /**
     * Lettuce connection factory pointing at this server (database 0, no password, no TLS).
     *
     * @return an unstarted factory; the Spring lifecycle starts and stops it
     */
    public LettuceConnectionFactory connectionFactory() {
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host(), port()));
    }

    /**
     * Stops the server; the in-memory data is discarded.
     *
     * @throws UncheckedIOException when the server socket cannot be closed
     */
    @Override
    public void close() {
        if (!server.isRunning()) {
            return;
        }
        try {
            server.stop();
            LOG.info("local mode: in-process Redis stopped");
        } catch (IOException exc) {
            throw new UncheckedIOException("cannot stop the local-mode in-process Redis server", exc);
        }
    }

    /**
     * Matches when the service runs in local mode ({@code AGENT_RUNTIME_MODE=local}, normalised the same way as
     * {@link AgentRuntimeConfig#fromEnv}).
     *
     * @since 2026-12-18
     */
    public static final class LocalModeCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String mode = context.getEnvironment().getProperty("AGENT_RUNTIME_MODE", "server");
            return "local".equals(mode.strip().toLowerCase(Locale.ROOT));
        }
    }
}
