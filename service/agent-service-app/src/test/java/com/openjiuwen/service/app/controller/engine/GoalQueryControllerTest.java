/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalStatistics;
import com.openjiuwen.service.spec.goal.GoalStatus;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GoalQueryControllerTest {
    private final InMemoryGoalService service = new InMemoryGoalService();
    private final GoalQueryController controller = new GoalQueryController(service);

    @Test
    void statisticsAndListUseTheSameScope() {
        assertThat(controller.statistics("a", null, null, null).achievementRate()).isNaN();
        GoalContext goal = service.create(new CreateGoal("a", "s", null, "u", "book"));
        service.create(new CreateGoal("a", "other", null, "u", "other"));
        goal.setStatus(GoalStatus.CLOSED);
        goal.setOutcome(GoalOutcome.PARTIAL);
        goal.setCloseReason(GoalCloseReason.CANNOT_CONTINUE);
        service.commit(goal);
        GoalStatistics stats = controller.statistics("a", "s", "CLOSED", "u", null, null);
        assertThat(stats.total()).isEqualTo(1);
        assertThat(stats.achieved()).isEqualTo(1);
        assertThat(controller.list("a", "s", "u", "CLOSED", null, null)).singleElement()
                .satisfies(item -> assertThat(item.outcome()).isEqualTo(GoalOutcome.PARTIAL));
    }

    @Test
    void invalidFiltersAndMissingGoalsAreClientErrors() {
        assertThatThrownBy(() -> controller.list("a", null, null, "wrong", null, null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> controller.statistics("a", null, Instant.now(), Instant.EPOCH))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> controller.goal("a", "missing")).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
