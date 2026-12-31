/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.OutputEvent;

import reactor.core.publisher.Flux;

import org.junit.jupiter.api.Test;

import java.time.Duration;

/**
 * Checks event ordering and isolation of slow consumers.
 *
 * @since 0.1.6
 */
class EventLogTest {
    @Test
    void stream_reconnectAfterCancellation_replaysOnlyRetainedEvents() {
        EventLog log = new EventLog("goal");
        Flux<OutputEvent> events = log.stream(1L);
        log.emit("run", null, EventType.RUN_STATE, "start");
        var first = events.take(1).collectList().toFuture();
        OutputEvent text = log.emit("run", null, EventType.MESSAGE, "chunk");
        OutputEvent answer = log.emit("run", null, EventType.RESULT, "answer");
        log.completeAll();

        assertThat(first.orTimeout(2, java.util.concurrent.TimeUnit.SECONDS).join()).containsExactly(text);
        assertThat(events.collectList().block(Duration.ofSeconds(2))).containsExactly(answer);
        assertThat(log.stream(answer.sequence()).collectList().block(Duration.ofSeconds(2))).isEmpty();
    }
}
