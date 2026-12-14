/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for {@link GoalContext} and its value types.
 *
 * @since 0.1.6
 */
class GoalContextTest {

    @Test
    void setPlans_listChangedAfterwards_contextUnchanged() {
        // Given
        GoalContext goal = new GoalContext();
        List<GoalPlan> plans = new ArrayList<>();
        plans.add(new GoalPlan(1, true, List.of()));

        // When
        goal.setPlans(plans);
        plans.add(new GoalPlan(2, false, List.of()));

        // Then
        assertThat(goal.getPlans()).hasSize(1);
    }

    @Test
    void setResumeInfo_null_treatedAsNone() {
        // Given
        GoalContext goal = new GoalContext();

        // When
        goal.setResumeInfo(null);

        // Then
        assertThat(goal.getResumeInfo().isPending()).isFalse();
    }

    @Test
    void constructor_planVersionZero_throws() {
        // Given + When + Then
        assertThatThrownBy(() -> new GoalPlan(0, true, List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void of_goalWithEveryFieldSet_summaryMatches() {
        // Given
        GoalContext goal = new GoalContext();
        goal.setGoalId("goal-1");
        goal.setSessionId("session-1");
        goal.setUserId("user-1");
        goal.setDescription("book a hotel");
        goal.setStatus(GoalStatus.CLOSED);
        goal.setOutcome(GoalOutcome.PARTIAL);
        goal.setCloseReason(GoalCloseReason.CANNOT_CONTINUE);
        goal.setCreatedAt(Instant.EPOCH);
        goal.setClosedAt(Instant.EPOCH.plusSeconds(60));

        // When
        GoalSummary summary = GoalSummary.of(goal);

        // Then
        assertThat(summary.isClosed()).isTrue();
        assertThat(summary.outcome()).isEqualTo(GoalOutcome.PARTIAL);
        assertThat(summary.closedAt()).isEqualTo(Instant.EPOCH.plusSeconds(60));
    }

    @Test
    void toString_todoWithCheckpoint_doesNotPrintCheckpoint() {
        // Given
        GoalTodo todo = new GoalTodo("todo-1", "book-hotel", "RUNNING", null, "secret-state", Map.of());

        // When
        String text = todo.toString();

        // Then
        assertThat(text).contains("hasCheckpoint=true").doesNotContain("secret-state");
    }

    @Test
    void withDetail_existingTodo_addsDetail() {
        // Given
        GoalTodo todo = new GoalTodo("todo-1", "book-hotel", "PENDING", null, null, Map.of("key", "a"));

        // When
        GoalTodo changed = GoalContext.withDetail(todo, "extra", 1);

        // Then
        assertThat(changed.details()).containsEntry("key", "a").containsEntry("extra", 1);
        assertThat(todo.details()).doesNotContainKey("extra");
    }
}
