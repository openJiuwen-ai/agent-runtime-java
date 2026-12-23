/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.goal.GoalConstraint;
import com.openjiuwen.service.spec.goal.GoalFact;
import com.openjiuwen.service.spec.goal.GoalInteraction;
import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalTodo;
import com.openjiuwen.service.spec.security.AuthorizedResource;
import org.springframework.http.HttpStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.server.ResponseStatusException;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalService;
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
 * <p>They read what the goal service stored, so they answer while the agent is offline. Access is
 * controlled through {@link AuthorizedResource} when the security of the service is enabled; the
 * endpoints are meant for an operations plane, not for the users whose goals they show. The
 * answers leave out what only the agent and the runtime need: the data the agent keeps for
 * itself and the material that resumes an interrupted call.
 *
 * @since 0.1.6
 */
@RestController
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "openjiuwen.service.engine.enabled", havingValue = "true", matchIfMissing = true)
public class GoalQueryController {
    private static final String BASE = "/v1/agents/{agentId}/goals";

    private final GoalService goals;

    public GoalQueryController(GoalService goals) {
        this.goals = goals;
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
    @AuthorizedResource(resource = "goal", action = "read")
    public List<GoalSummary> list(@PathVariable String agentId,
            @RequestParam(name = "session_id", required = false) String sessionId,
            @RequestParam(name = "user_id", required = false) String userId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "closed_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom,
            @RequestParam(name = "closed_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        return goals.query(query(agentId, sessionId, userId, status, closedFrom, closedTo));
    }

    private static GoalQuery query(String agentId, String sessionId, String userId, String status,
            Instant closedFrom, Instant closedTo) {
        if (closedFrom != null && closedTo != null && closedFrom.isAfter(closedTo)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "closed_from must not exceed closed_to");
        }
        try {
            List<GoalStatus> statuses = status == null || status.isBlank() ? List.of()
                    : Arrays.stream(status.split(",", -1)).map(String::trim).map(GoalStatus::valueOf).toList();
            return new GoalQuery(agentId, sessionId, userId, statuses, closedFrom, closedTo);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid goal status");
        }
    }

    /**
     * Returns one goal as the operations plane shows it.
     *
     * @param agentId agent identifier
     * @param goalId goal identifier
     * @return the goal without what only the agent and the runtime need
     */
    @GetMapping(BASE + "/{goalId}")
    @AuthorizedResource(resource = "goal", action = "read", resourceIdProperty = "goalId")
    public PublicGoal goal(@PathVariable String agentId, @PathVariable String goalId) {
        GoalContext context = require(agentId, goalId);
        return PublicGoal.of(context);
    }

    /**
     * Returns how the state of one goal changed over time.
     *
     * @param agentId agent identifier
     * @param goalId goal identifier
     * @return the record of state changes
     */
    @GetMapping(BASE + "/{goalId}/history")
    @AuthorizedResource(resource = "goal", action = "read", resourceIdProperty = "goalId")
    public Map<String, Object> history(@PathVariable String agentId, @PathVariable String goalId) {
        GoalContext context = require(agentId, goalId);
        return Map.of("goalId", goalId, "statusChanges", context.getStatusChanges());
    }

    /**
     * Returns statistics over the goals of an agent.
     *
     * @param sessionId session identifier filter
     * @param status state filter
     *
     * @param agentId agent identifier
     * @param userId user identifier filter
     * @param closedFrom earliest closing time
     * @param closedTo latest closing time
     * @return the statistics
     */
    @GetMapping(BASE + "/statistics")
    @AuthorizedResource(resource = "goal", action = "read")
    public GoalStatistics statistics(@PathVariable String agentId,
            @RequestParam(name = "session_id", required = false) String sessionId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "user_id", required = false) String userId,
            @RequestParam(name = "closed_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom,
            @RequestParam(name = "closed_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        return goals.statistics(query(agentId, sessionId, userId, status, closedFrom, closedTo));
    }

    /** Java callers of the original unscoped statistics method. */
    public GoalStatistics statistics(String agentId, String userId, Instant closedFrom, Instant closedTo) {
        return statistics(agentId, null, null, userId, closedFrom, closedTo);
    }

    private GoalContext require(String agentId, String goalId) {
        GoalContext context;
        try {
            context = goals.read(goalId);
        } catch (GoalNotFoundException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "goal not found");
        }
        if (!agentId.equals(context.getAgentId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "goal not found");
        }
        return context;
    }

    /**
     * A goal as the operations plane shows it. It leaves out the data the agent keeps under names
     * of its own, the material that resumes an interrupted call, and the content of the answers
     * given so far.
     */
    public record PublicGoal(String goalId, String sessionId, String userId, String description,
            List<GoalConstraint> constraints, GoalStatus status, GoalWaitReason waitReason, String outcome,
            String closeReason, String conclusionDescription, List<GoalPlan> plans, List<GoalFact> facts,
            List<GoalInteraction> interactions, List<com.openjiuwen.service.spec.goal.GoalStatusChange> statusChanges,
            Instant createdAt, Instant closedAt) {

        static PublicGoal of(GoalContext goal) {
            List<GoalPlan> plans = new java.util.ArrayList<>();
            for (GoalPlan plan : goal.getPlans()) {
                List<GoalTodo> todos = new java.util.ArrayList<>();
                for (GoalTodo todo : plan.todos()) {
                    todos.add(new GoalTodo(todo.todoId(), todo.capability(), todo.status(), todo.result(), null,
                            todo.details()));
                }
                plans.add(new GoalPlan(plan.version(), plan.confirmed(), todos));
            }
            List<GoalInteraction> interactions = new java.util.ArrayList<>();
            for (GoalInteraction interaction : goal.getInteractions()) {
                interactions.add(new GoalInteraction(interaction.interactionId(), interaction.type(),
                        interaction.request(), null));
            }
            return new PublicGoal(goal.getGoalId(), goal.getSessionId(), goal.getUserId(), goal.getDescription(),
                    goal.getConstraints(), goal.getStatus(), goal.getWaitReason(),
                    goal.getOutcome() == null ? null : goal.getOutcome().name(),
                    goal.getCloseReason() == null ? null : goal.getCloseReason().name(),
                    goal.getConclusionDescription(), plans, goal.getFacts(), interactions, goal.getStatusChanges(),
                    goal.getCreatedAt(), goal.getClosedAt());
        }
    }
}
