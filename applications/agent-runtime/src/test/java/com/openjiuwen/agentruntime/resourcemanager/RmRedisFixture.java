/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.io.IOException;
import java.io.UncheckedIOException;

import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.github.fppt.jedismock.RedisServer;

/**
 * Test fixture: an in-process jedis-mock Redis plus a {@link StringRedisTemplate} on it (the Java counterpart
 * of the {@code redis_client} fakeredis fixture of tests/conftest.py).
 *
 * @since 2026-12-18
 */
final class RmRedisFixture implements AutoCloseable {
    /** RM key prefix used by the Python tests ({@code rm_key_prefix()} with an empty user prefix). */
    static final String PREFIX = "{resource_manager}";

    private final RedisServer server;

    private final LettuceConnectionFactory factory;

    private final StringRedisTemplate redis;

    private RmRedisFixture(RedisServer server, LettuceConnectionFactory factory) {
        this.server = server;
        this.factory = factory;
        this.redis = new StringRedisTemplate(factory);
    }

    /**
     * Starts a server and connects a template to it.
     *
     * @return the fixture
     */
    static RmRedisFixture start() {
        try {
            RedisServer server = RedisServer.newRedisServer().start();
            LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(server.getHost(), server.getBindPort()));
            factory.afterPropertiesSet();
            factory.start();
            return new RmRedisFixture(server, factory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    StringRedisTemplate redis() {
        return redis;
    }

    /**
     * New state facade with the test key prefix.
     *
     * @param useLua explicit mode
     * @return state facade
     */
    ResourceState state(boolean useLua) {
        return new ResourceState(redis, new RMKeys(PREFIX), useLua);
    }

    /** FLUSHALL between tests (the Python fixture creates a fresh FakeRedis per test). */
    void flushAll() {
        try (RedisConnection connection = factory.getConnection()) {
            connection.serverCommands().flushAll();
        }
    }

    @Override
    public void close() {
        factory.destroy();
        try {
            server.stop();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
