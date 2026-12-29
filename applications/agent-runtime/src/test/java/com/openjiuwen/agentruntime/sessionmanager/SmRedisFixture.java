/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.io.IOException;
import java.util.List;

import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.github.fppt.jedismock.RedisServer;

/**
 * Test fixture shared by the session manager state suites: one jedis-mock server plus a
 * {@link StringRedisTemplate} on it (the Java counterpart of the {@code redis_client} FakeRedis
 * fixture of agent_runtime/tests/conftest.py).
 *
 * @since 2026-12-18
 */
final class SmRedisFixture implements AutoCloseable {
    /** Default SM prefix without a user prefix ({@code sm_key_prefix()}). */
    static final String PREFIX = "{session_manager}";

    private final RedisServer server;

    private final LettuceConnectionFactory factory;

    private final StringRedisTemplate redis;

    private SmRedisFixture(RedisServer server, LettuceConnectionFactory factory, StringRedisTemplate redis) {
        this.server = server;
        this.factory = factory;
        this.redis = redis;
    }

    /**
     * Starts a fresh jedis-mock server and a template bound to it.
     *
     * @return the fixture
     * @throws IOException when the server cannot start
     */
    static SmRedisFixture start() throws IOException {
        RedisServer server = RedisServer.newRedisServer().start();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(server.getHost(), server.getBindPort()));
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        return new SmRedisFixture(server, factory, redis);
    }

    StringRedisTemplate redis() {
        return redis;
    }

    @Override
    public void close() throws IOException {
        factory.destroy();
        server.stop();
    }

    /**
     * Attaches a list appender to the logger of {@code type} (the Java counterpart of pytest
     * {@code caplog}).
     *
     * @param type class whose logger is captured
     * @return the started appender
     */
    static ListAppender<ILoggingEvent> captureLogs(Class<?> type) {
        Logger logger = (Logger) LoggerFactory.getLogger(type);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    /**
     * Detaches an appender created by {@link #captureLogs}.
     *
     * @param type class whose logger was captured
     * @param appender the appender
     */
    static void releaseLogs(Class<?> type, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
        appender.stop();
    }

    /**
     * Formatted messages captured so far.
     *
     * @param appender the appender
     * @return the messages
     */
    static List<String> messages(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
