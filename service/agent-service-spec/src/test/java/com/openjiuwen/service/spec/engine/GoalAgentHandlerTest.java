/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Unit tests for the default methods of {@link GoalAgentHandler}.
 *
 * @since 0.1.6
 */
class GoalAgentHandlerTest {

    private final GoalAgentHandler agent = (request, observer) -> observer.onComplete();

    @Test
    void supportsGoals_notOverridden_isFalse() {
        // Given + When + Then
        assertThat(agent.supportsGoals()).isFalse();
    }

    @Test
    void decideInput_notOverridden_startsNewGoal() {
        // Given
        InputContext context = new InputContext(new ServeRequest(), List.of(), List.of());

        // When
        InputDecision decision = agent.decideInput(context);

        // Then
        assertThat(decision.isNewGoal()).isTrue();
    }

    @Test
    void prepareGoal_notOverridden_hasNoInstance() {
        // Given
        GoalStart start = new GoalStart("goal-1", "session-1", new TrustedSubject(null, "user-1", null));

        // When + Then
        assertThat(agent.prepareGoal(start)).isEmpty();
    }

    @Test
    void maxConcurrentGoals_notOverridden_isUnlimited() {
        // Given + When
        int limit = agent.maxConcurrentGoals("session-1");

        // Then
        assertThat(limit).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void continueGoal_blankGoalId_throws() {
        // Given + When + Then
        assertThatThrownBy(() -> InputDecision.continueGoal(" ")).isInstanceOf(IllegalArgumentException.class);
    }
}
