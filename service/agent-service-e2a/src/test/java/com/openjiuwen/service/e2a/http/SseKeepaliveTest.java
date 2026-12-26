/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.ingress.E2AExecutors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests the idle timer of a streamed answer. The idle period is shortened so the tests do not wait ten
 * seconds; the timer logic is the same.
 *
 * @since 2026-12-18
 */
class SseKeepaliveTest {

    /** Idle period used by the tests, in milliseconds. */
    private static final long IDLE = 40L;

    private ScheduledExecutorService scheduler;
    private AtomicInteger comments;
    private SseKeepalive keepalive;

    @BeforeEach
    void setUp() {
        scheduler = E2AExecutors.scheduler("keepalive-test-");
        comments = new AtomicInteger();
        keepalive = new SseKeepalive(scheduler, comments::incrementAndGet, IDLE);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("an idle stream gets one comment per idle period")
    void start_streamStaysIdle_writesCommentEachPeriod() throws Exception {
        // Given
        keepalive.start();

        // When: the stream stays idle for several periods
        Thread.sleep(IDLE * 3 + IDLE / 2);

        // Then
        assertThat(comments.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("a frame resets the timer, so a busy stream gets no comment")
    void touch_framesArriveBeforePeriod_writesNoComment() throws Exception {
        // Given
        keepalive.start();

        // When: a frame arrives before each period ends
        for (int i = 0; i < 6; i++) {
            Thread.sleep(IDLE / 2);
            keepalive.touch();
        }

        // Then
        assertThat(comments.get()).isZero();
    }

    @Test
    @DisplayName("a stopped stream gets no further comment")
    void stop_afterStop_writesNoFurtherComment() throws Exception {
        // Given
        keepalive.start();
        keepalive.stop();

        // When
        Thread.sleep(IDLE * 3);

        // Then
        assertThat(comments.get()).isZero();
    }

    @Test
    @DisplayName("a timer that fires late cannot re-arm a stopped stream")
    void stop_timerAboutToFire_doesNotRearm() throws Exception {
        // Given: the timer is about to fire when the stream stops
        keepalive.start();
        Thread.sleep(IDLE / 2);
        keepalive.stop();

        // When: long enough for a missed stop to have re-armed and fired again
        Thread.sleep(IDLE * 4);

        // Then
        assertThat(comments.get()).isZero();
    }

    @Test
    @DisplayName("start called twice keeps a single timer, so stop cancels all of them")
    void start_calledTwiceThenStop_writesNoComment() throws Exception {
        // Given
        keepalive.start();
        keepalive.start();

        // When: a second timer, if one had been added, would outlive the stop and fire later
        keepalive.stop();
        Thread.sleep(IDLE * 3);

        // Then
        assertThat(comments.get()).isZero();
    }

    @Test
    @DisplayName("start after stop does nothing")
    void start_afterStop_writesNoComment() throws Exception {
        // Given
        keepalive.stop();

        // When
        keepalive.start();
        Thread.sleep(IDLE * 2);

        // Then
        assertThat(comments.get()).isZero();
    }
}
