/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.OutputEvent;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EventLogTest {
    @Test
    void stream_reconnectAfterCancellation_replaysOnlyRetainedEvents() {
        EventLog log = new EventLog("goal");
        Flux<OutputEvent> events = log.stream(1L);
        log.emit("run", null, EventType.RUN_STATE, "start");
        List<OutputEvent> first = new ArrayList<>();
        events.take(1).subscribe(first::add);
        OutputEvent text = log.emit("run", null, EventType.MESSAGE, "chunk");
        OutputEvent answer = log.emit("run", null, EventType.RESULT, "answer");
        log.completeAll();

        assertThat(first).containsExactly(text);
        assertThat(events.collectList().block(Duration.ofSeconds(2))).containsExactly(answer);
        assertThat(log.streamLive().collectList().block(Duration.ofSeconds(2))).isEmpty();
    }
}
