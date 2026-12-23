/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;

/**
 * Unit tests for {@link OutputEvent} and {@link EventType}.
 *
 * @since 0.1.6
 */
class OutputEventTest {

    @Test
    void isRetained_keyEvents_retained() {
        // Given
        EnumSet<EventType> keyEvents = EnumSet.of(EventType.INTERACTION_REQUIRED, EventType.ARTIFACT, EventType.RESULT,
                EventType.RUN_STATE, EventType.ERROR);

        // When + Then
        keyEvents.forEach(type -> assertThat(eventOfType(type).isRetained()).as("%s is retained", type).isTrue());
    }

    @Test
    void isRetained_transientEvents_notRetained() {
        // Given
        EnumSet<EventType> transientEvents = EnumSet.of(EventType.MESSAGE, EventType.PROGRESS, EventType.CUSTOM);

        // When + Then
        transientEvents.forEach(type -> assertThat(eventOfType(type).isRetained()).as("%s is not retained", type)
                .isFalse());
    }

    @Test
    void constructor_negativeSequence_throws() {
        // Given + When + Then
        assertThatThrownBy(() -> new OutputEvent("goal-1", "run-1", null, -1, EventType.MESSAGE, "text"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sequence");
    }

    private static OutputEvent eventOfType(EventType type) {
        return new OutputEvent("goal-1", "run-1", "message-1", 1, type, "payload");
    }
}
