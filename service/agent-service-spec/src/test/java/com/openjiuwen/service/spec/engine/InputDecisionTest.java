/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Unit tests for {@link InputDecision}, {@link Clarification} and {@link RemoteCallRequest}.
 *
 * @since 0.1.6
 */
class InputDecisionTest {
    @Test
    void newGoal_withDescription_keepsDescriptionAndNamesNoGoal() {
        // When
        InputDecision decision = InputDecision.newGoal("预订上海的酒店");

        // Then
        assertThat(decision.isNewGoal()).isTrue();
        assertThat(decision.isClarification()).isFalse();
        assertThat(decision.description()).isEqualTo("预订上海的酒店");
        assertThat(decision.goalId()).isNull();
    }

    @Test
    void newGoal_blankDescription_hasNoDescription() {
        assertThat(InputDecision.newGoal("  ").description()).isNull();
        assertThat(InputDecision.newGoal().description()).isNull();
    }

    @Test
    void continueGoal_andModifyGoal_nameTheGoal() {
        // When + Then
        assertThat(InputDecision.continueGoal("goal-1").isModification()).isFalse();
        assertThat(InputDecision.modifyGoal("goal-1").isModification()).isTrue();
        assertThat(InputDecision.modifyGoal("goal-1").isNewGoal()).isFalse();
        assertThatThrownBy(() -> InputDecision.continueGoal(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void clarify_namesNoGoalAndCarriesTheChoices() {
        // Given
        Clarification question = new Clarification("您指的是哪一项？",
                List.of(new Clarification.Choice("goal-1", "订酒店")));

        // When
        InputDecision decision = InputDecision.clarify(question);

        // Then
        assertThat(decision.isClarification()).isTrue();
        assertThat(decision.isNewGoal()).isFalse();
        assertThat(decision.goalId()).isNull();
        assertThat(decision.clarification().goals()).hasSize(1);
        assertThatThrownBy(() -> new Clarification(" ", List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InputDecision.clarify(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void remoteCallRequest_requiresToolCallAndCapability() {
        assertThatThrownBy(() -> new RemoteCallRequest(" ", "hotel", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RemoteCallRequest("call-1", " ", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new RemoteCallRequest("call-1", "hotel", "book").capability()).isEqualTo("hotel");
    }

    @Test
    void runObserver_isAStreamObserver_withTheRemoteCall() {
        assertThat(QueryStreamObserver.class).isAssignableFrom(GoalRunObserver.class);
    }
}
