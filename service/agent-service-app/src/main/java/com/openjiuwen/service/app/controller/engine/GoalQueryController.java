/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalStatistics;
import com.openjiuwen.service.spec.goal.GoalSummary;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The operations endpoints over the goals of one agent.
 *
 * <p>They read what the goal service stored, so they answer while the agent is offline. The first
 * version has no access control and is meant for a trusted network.
 *
 * @since 0.1.6
 */
@RestController
@ConditionalOnWebApplication
public class GoalQueryController {
    private static final String BASE = "/v1/agents/{agentId}/goals";

    private final GoalService goals;

    private final org.springframework.beans.factory.ObjectProvider<RuntimeEngine> engine;

    public GoalQueryController(GoalService goals,
            org.springframework.beans.factory.ObjectProvider<RuntimeEngine> engine) {
        this.goals = goals;
        this.engine = engine;
    }

    /**
     * Returns the goals of an agent.
     *
     * @param agentId agent identifier
     * @param sessionId session identifier filter
     * @param userId user identifier filter
     * @param status state filter
     * @param closedFrom earliest closing time
     * @param closedTo latest closing time
     * @return goal summaries
     */
    @GetMapping(BASE)
    public List<GoalSummary> list(@PathVariable String agentId,
            @RequestParam(name = "session_id", required = false) String sessionId,
            @RequestParam(name = "user_id", required = false) String userId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "closed_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom,
            @RequestParam(name = "closed_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        List<GoalStatus> statuses = status == null || status.isBlank() ? List.of()
                : Arrays.stream(status.split(",")).map(String::trim).map(GoalStatus::valueOf).toList();
        return goals.query(new GoalQuery(agentId, sessionId, userId, statuses, closedFrom, closedTo)).stream()
                .map(this::withRuntimeView).toList();
    }

    /**
     * Adds what the runtime engine holds a waiting goal for. When a remote capability asks the
     * user a question, the engine knows that the goal waits for the user, while the agent's own
     * record still says it waits for a remote result.
     *
     * @param summary the summary the agent wrote
     * @return the summary, with the wait reason of the runtime engine when it has one
     */
    private GoalSummary withRuntimeView(GoalSummary summary) {
        RuntimeEngine runtime = engine.getIfAvailable();
        if (runtime == null || summary.status() != GoalStatus.WAITING) {
            return summary;
        }
        GoalExecutionView view = runtime.goal(summary.goalId()).block(java.time.Duration.ofSeconds(2));
        if (view == null || view.waitingFor() == null || view.waitingFor().name().equals(summary.waitReason() == null ? "" : summary.waitReason().name())) {
            return summary;
        }
        com.openjiuwen.service.spec.goal.GoalWaitReason reason = com.openjiuwen.service.spec.goal.GoalWaitReason
                .valueOf(view.waitingFor().name());
        return new GoalSummary(summary.goalId(), summary.sessionId(), summary.userId(), summary.description(),
                summary.status(), reason, summary.outcome(), summary.closeReason(), summary.createdAt(),
                summary.closedAt());
    }

    /**
     * Returns the full context of one goal.
     *
     * @param agentId agent identifier
     * @param goalId goal identifier
     * @return the goal context
     */
    @GetMapping(BASE + "/{goalId}")
    public GoalContext goal(@PathVariable String agentId, @PathVariable String goalId) {
        GoalContext context = goals.read(goalId);
        if (!agentId.equals(context.getAgentId())) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "goal not found");
        }
        return context;
    }

    /**
     * Returns how the state of one goal changed over time.
     *
     * @param agentId agent identifier
     * @param goalId goal identifier
     * @return the record of state changes
     */
    @GetMapping(BASE + "/{goalId}/history")
    public Map<String, Object> history(@PathVariable String agentId, @PathVariable String goalId) {
        GoalContext context = goal(agentId, goalId);
        return Map.of("goalId", goalId, "statusChanges", context.getStatusChanges());
    }

    /**
     * Returns statistics over the goals of an agent.
     *
     * @param agentId agent identifier
     * @param userId user identifier filter
     * @param closedFrom earliest closing time
     * @param closedTo latest closing time
     * @return the statistics
     */
    @GetMapping(BASE + "/statistics")
    public GoalStatistics statistics(@PathVariable String agentId,
            @RequestParam(name = "user_id", required = false) String userId,
            @RequestParam(name = "closed_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom,
            @RequestParam(name = "closed_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        return goals.statistics(new GoalQuery(agentId, null, userId, List.of(), closedFrom, closedTo));
    }
}
