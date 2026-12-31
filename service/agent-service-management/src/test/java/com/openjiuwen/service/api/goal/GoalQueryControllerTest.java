/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.api.goal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.service.api.autoconfigure.GoalApiAutoConfiguration;
import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Checks goal visibility and aggregation in the read-only API.
 *
 * @since 0.1.6
 */
class GoalQueryControllerTest {
    private static final String ROOT = "/v1/agents/travel/goals";
    private static final TrustedSubject OWNER = new TrustedSubject("t", "u", "s", "p");

    private final GoalService goals = new InMemoryGoalService();
    private final WebApplicationContextRunner host = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GoalApiAutoConfiguration.class))
            .withBean(GoalService.class, () -> goals);

    @Test
    void queryOnlyHostAppliesScopeBeforeAggregation() {
        GoalContext goal = create("u", "t", "s", "p");
        goal.setStatus(GoalStatus.WAITING);
        goal.setWaitReason(GoalWaitReason.USER_INPUT);
        goals.commit(goal);
        String hidden = create("u", "t", "s", "p").getGoalId();
        create("other", "t", "s", "p");
        create("u", "another", "s", "p");
        create("u", "t", "another", "p");
        create("u", "t", "s", "another");
        host.withBean(FineGrainedAuthorizer.class, () -> request ->
                hidden.equals(request.extensions().get("goalId"))
                        ? AuthorizationResult.deny("hidden") : AuthorizationResult.allow()).run(context -> {
            assertThat(context).doesNotHaveBean(RuntimeEngine.class).hasSingleBean(GoalQueryController.class);
            MockMvc mvc = MockMvcBuilders.standaloneSetup(context.getBean(GoalQueryController.class)).build();
            mvc.perform(get(ROOT + "?session_id=C1").requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].goalId").value(goal.getGoalId()));
            mvc.perform(get(ROOT + "/statistics").requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
            mvc.perform(get(ROOT + "/statistics?user_id=other").requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            String path = ROOT + "/" + goal.getGoalId();
            mvc.perform(get(path).requestAttr(EntryAccess.SUBJECT, OWNER)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("WAITING")).andExpect(jsonPath("$.waitReason")
                            .value("USER_INPUT"))
                    .andExpect(jsonPath("$.goalId").value(goal.getGoalId()));
            mvc.perform(get(path + "/history").requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.statusChanges.length()").value(2));
            for (String inaccessible : new String[] {path.replace("travel", "other"), ROOT + "/" + hidden,
                    ROOT + "/" + hidden + "/history", ROOT + "/missing"}) {
                mvc.perform(get(inaccessible).requestAttr(EntryAccess.SUBJECT, OWNER)).andExpect(status().isNotFound());
            }
            mvc.perform(get(ROOT).header("X-User-Id", "u")).andExpect(status().isUnauthorized());
        });
    }

    @Test
    void listAndStatisticsApplyIdenticalFiltersBeforeAggregation() {
        GoalContext partial = create("u", "t", "s", "p");
        partial.setStatus(GoalStatus.CLOSED);
        partial.setOutcome(GoalOutcome.PARTIAL);
        partial.setCloseReason(GoalCloseReason.CANNOT_CONTINUE);
        goals.commit(partial);
        create("u", "t", "s", "p");
        goals.create(new CreateGoal("travel", "C2", "t", "u", "other", "s", "p"));
        host.run(ctx -> {
            MockMvc mvc = MockMvcBuilders.standaloneSetup(ctx.getBean(GoalQueryController.class)).build();
            String filter = "?session_id=C1&user_id=u&status=CLOSED";
            mvc.perform(get(ROOT + filter).requestAttr(EntryAccess.SUBJECT, OWNER)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].outcome").value("PARTIAL"));
            mvc.perform(get(ROOT + "/statistics" + filter).requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                    .andExpect(jsonPath("$.achieved").value(1));
            mvc.perform(get(ROOT + "/statistics?session_id=C2").requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
            for (String path : new String[] {ROOT, ROOT + "/statistics"}) {
                mvc.perform(get(path).header("status", "invalid").requestAttr(EntryAccess.SUBJECT, OWNER))
                        .andExpect(status().isOk());
                mvc.perform(get(path + "?closed_from=invalid").requestAttr(EntryAccess.SUBJECT, OWNER))
                        .andExpect(status().isBadRequest());
                mvc.perform(get(path + "?status=CLOSED,").requestAttr(EntryAccess.SUBJECT, OWNER))
                        .andExpect(status().isBadRequest());
                mvc.perform(get(path + "?closed_from=2026-01-02T00:00:00Z&closed_to=2026-01-01T00:00:00Z")
                        .requestAttr(EntryAccess.SUBJECT, OWNER)).andExpect(status().isBadRequest());
            }
        });
    }

    @Test
    void listAndStatisticsUseOnlyExplicitRequestFilters() {
        create("u", "t", "s", "p");
        goals.create(new CreateGoal("travel", "C2", "t", "u", "other", "s", "p"));
        host.run(ctx -> {
            MockMvc mvc = MockMvcBuilders.standaloneSetup(ctx.getBean(GoalQueryController.class)).build();
            mvc.perform(get(ROOT).param("session_id[]", "C1").param("!status", "CLOSED")
                            .requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].sessionId").value("C1"));
            mvc.perform(get(ROOT + "/statistics").param("status[]", "CLOSED")
                            .requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            mvc.perform(get(ROOT + "/statistics").param("session_id", "C2").param("session_id[]", "missing")
                            .param("status", "CLOSED", "ACTIVE").requestAttr(EntryAccess.SUBJECT, OWNER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        });
    }

    @Test
    void querySwitchAndServicePresenceAreIndependentOfEngine() {
        host.withPropertyValues("openjiuwen.service.api.goals=false").run(ctx ->
                assertThat(ctx).doesNotHaveBean(GoalQueryController.class));
        new WebApplicationContextRunner().withConfiguration(AutoConfigurations.of(GoalApiAutoConfiguration.class))
                .run(ctx -> assertThat(ctx).doesNotHaveBean(GoalQueryController.class));
    }

    private GoalContext create(String user, String tenant, String space, String project) {
        return goals.create(new CreateGoal("travel", "C1", tenant, user, "trip", space, project));
    }
}
