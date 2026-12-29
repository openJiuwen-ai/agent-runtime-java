/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.github.fppt.jedismock.RedisServer;

/**
 * Tests of the single-leader job runner used by the agent_runtime/main.py background jobs.
 *
 * @since 2026-12-18
 */
class JobRunnerTest {
    private RedisServer server;

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() throws IOException {
        server = RedisServer.newRedisServer().start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(server.getHost(),
            server.getBindPort()));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
    }

    @AfterEach
    void tearDown() throws IOException {
        factory.destroy();
        server.stop();
    }

    @Test
    void start_runOnStart_ticksOnceAndReleasesLock() throws InterruptedException {
        // Given a job that runs right after start
        CountDownLatch ticked = new CountDownLatch(1);
        JobRunner job = JobRunner.builder(redis, "host:abcd1234", "t_job", ticked::countDown)
            .intervalSec(30).lockKey("p{agent_runtime:job:t_job}").runOnStart(true).tickTimeoutSec(5.0).build();
        // When
        job.start();
        boolean ran = ticked.await(10, TimeUnit.SECONDS);
        waitForTicks(job, 1);
        // The tick counters are updated before the lock release (same order as Python _safe_tick), so wait
        // for the release instead of racing stop() against it (stop() interrupts an in-flight release).
        boolean released = waitForKeyGone("p{agent_runtime:job:t_job}");
        job.stop();
        // Then the tick ran, was counted ok and the execution lock was released
        assertThat(ran).isTrue();
        Map<String, Object> snapshot = job.snapshot();
        assertThat(snapshot).containsEntry("ok_ticks", 1L).containsEntry("name", "t_job")
            .containsEntry("instance_id", "host:abcd1234");
        assertThat(released).isTrue();
        assertThat(redis.hasKey("p{agent_runtime:job:t_job}")).isFalse();
    }

    @Test
    void start_tickThrows_countedAsError() throws InterruptedException {
        // Given a failing tick
        JobRunner job = JobRunner.builder(redis, "host:abcd1234", "bad_job", () -> {
            throw new IllegalStateException("boom");
        }).intervalSec(30).runOnStart(true).build();
        // When
        job.start();
        waitForTicks(job, 1);
        job.stop();
        // Then
        assertThat(job.snapshot()).containsEntry("error_ticks", 1L)
            .containsEntry("last_error", "IllegalStateException: boom");
    }

    private boolean waitForKeyGone(String key) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Boolean.TRUE.equals(redis.hasKey(key))) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
        return true;
    }

    private static void waitForTicks(JobRunner job, long count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (((Number) job.snapshot().get("ticks")).longValue() < count && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }
}
