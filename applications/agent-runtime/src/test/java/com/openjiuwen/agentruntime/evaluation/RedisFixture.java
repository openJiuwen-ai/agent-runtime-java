/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.openjiuwen.agentruntime.Config;
import com.openjiuwen.agentruntime.LocalRedisServer;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Test helper: an in-process jedis-mock Redis (the counterpart of the Python tests' {@code FakeRedis()}) plus a
 * {@link StringRedisTemplate} on it. Every facade built from {@link #redis()} shares the same server, like the
 * shared FakeRedis instance of the Python fixtures.
 *
 * @since 2026-12-18
 */
final class RedisFixture implements AutoCloseable {
    /** Config without a user key prefix (the variable is unset in the Python tests). */
    static final Config CONFIG = new Config(name -> null);

    private final LocalRedisServer server;
    private final LettuceConnectionFactory factory;
    private final StringRedisTemplate redis;

    private RedisFixture() {
        server = LocalRedisServer.start();
        factory = server.connectionFactory();
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
    }

    /**
     * Starts a fresh empty server.
     *
     * @return the fixture
     */
    static RedisFixture start() {
        return new RedisFixture();
    }

    /**
     * Template on the server.
     *
     * @return the template
     */
    StringRedisTemplate redis() {
        return redis;
    }

    @Override
    public void close() {
        factory.destroy();
        server.close();
    }
}
