/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.api.goal;

import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatistics;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalStatusChange;
import com.openjiuwen.service.spec.goal.GoalSummary;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * Read-only views of committed state. No live execution or engine is required.
 *
 * @since 0.1.6
 */
@RestController
public final class GoalQueryController {
    private static final String BASE = "/v1/agents/{agentId}/goals";

    private final GoalService goals;
    private final FineGrainedAuthorizer policy;

    public GoalQueryController(GoalService goals, FineGrainedAuthorizer policy) {
        this.goals = goals;
        this.policy = policy;
    }

    /**
     * Applies the owner and policy restrictions inside the query, before any pagination.
     *
     * @param agentId identifier of the addressed agent
     * @param request incoming HTTP request
     * @param sessionId identifier of the conversation
     * @param userId optional user filter
     * @param status optional goal status filter
     * @param closedFrom optional lower bound on the closing time
     * @param closedTo optional upper bound on the closing time
     * @return matching goal summaries visible to the caller
     */
    @GetMapping(BASE)
    public List<GoalSummary> list(@PathVariable String agentId, HttpServletRequest request,
            @RequestParam(name = "session_id", required = false) String sessionId,
            @RequestParam(name = "user_id", required = false) String userId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "closed_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom,
            @RequestParam(name = "closed_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        GoalAccess access = GoalAccess.from(request, agentId, policy);
        return goals.query(query(agentId, sessionId, userId, status, closedFrom, closedTo), access.scope("list"));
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
     * Returns a whitelist of public fields. Never serializes the agent's working data.
     *
     * @param agentId identifier of the addressed agent
     * @param goalId identifier of the goal
     * @param request incoming HTTP request
     * @return public view of the requested goal
     */
    @GetMapping(BASE + "/{goalId}")
    public PublicGoal goal(@PathVariable String agentId, @PathVariable String goalId, HttpServletRequest request) {
        GoalContext goal = require(agentId, goalId, request);
        return new PublicGoal(goal.getGoalId(), goal.getSessionId(), goal.getUserId(), goal.getDescription(),
                goal.getStatus(), goal.getWaitReason(), goal.getOutcome() == null ? null : goal.getOutcome().name(),
                goal.getCloseReason() == null ? null : goal.getCloseReason().name(), goal.getConclusionDescription(),
                goal.getCreatedAt(), goal.getClosedAt());
    }

    /**
     * Returns committed transitions, independent of a client's event cursor.
     *
     * @param agentId identifier of the addressed agent
     * @param goalId identifier of the goal
     * @param request incoming HTTP request
     * @return history visible to the caller for this goal
     */
    @GetMapping(BASE + "/{goalId}/history")
    public History history(@PathVariable String agentId, @PathVariable String goalId, HttpServletRequest request) {
        return new History(goalId, require(agentId, goalId, request).getStatusChanges());
    }

    /**
     * Statistics use the same visibility predicate as the list.
     *
     * @param agentId identifier of the addressed agent
     * @param request incoming HTTP request
     * @param sessionId identifier of the conversation
     * @param userId optional user filter
     * @param status optional goal status filter
     * @param closedFrom optional lower bound on the closing time
     * @param closedTo optional upper bound on the closing time
     * @return statistics for the matching visible goals
     */
    @GetMapping(BASE + "/statistics")
    public GoalStatistics statistics(@PathVariable String agentId, HttpServletRequest request,
            @RequestParam(name = "session_id", required = false) String sessionId,
            @RequestParam(name = "user_id", required = false) String userId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "closed_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom,
            @RequestParam(name = "closed_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        GoalAccess access = GoalAccess.from(request, agentId, policy);
        return goals.statistics(query(agentId, sessionId, userId, status, closedFrom, closedTo),
                access.scope("statistics"));
    }

    private GoalContext require(String agentId, String goalId, HttpServletRequest request) {
        GoalAccess access = GoalAccess.from(request, agentId, policy);
        GoalContext goal = goals.read(goalId);
        if (!access.visible(goal)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return goal;
    }

    @ExceptionHandler(GoalNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    void notFound() {
        // Do not disclose a difference between an absent and an inaccessible id.
    }

    @ExceptionHandler(UnsupportedOperationException.class)
    @ResponseStatus(HttpStatus.NOT_IMPLEMENTED)
    void noScopedQueries() {
        // A legacy store cannot apply restrictions before counting. Never fall back to an unscoped query.
    }

    /** Public projection of a goal. */
    public record PublicGoal(String goalId, String sessionId, String userId, String description,
            GoalStatus status, GoalWaitReason waitReason, String outcome, String closeReason,
            String conclusionDescription, Instant createdAt, Instant closedAt) {
    }

    /** Timeline of committed status changes. */
    public record History(String goalId, List<GoalStatusChange> statusChanges) {
    }
}
