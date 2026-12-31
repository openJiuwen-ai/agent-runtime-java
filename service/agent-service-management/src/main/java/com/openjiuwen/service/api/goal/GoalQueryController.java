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
import org.springframework.web.bind.annotation.BindParam;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ExtendedServletRequestDataBinder;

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

    @InitBinder("filters")
    void queryParametersOnly(ExtendedServletRequestDataBinder binder) {
        // MVC also binds matching HTTP headers by default. Filters come only from query parameters.
        binder.setHeaderPredicate(name -> false);
    }

    /**
     * Applies the owner and policy restrictions inside the query, before any pagination.
     *
     * @param agentId identifier of the addressed agent
     * @param request incoming HTTP request
     * @param filters optional query filters
     * @return matching goal summaries visible to the caller
     */
    @GetMapping(BASE)
    public List<GoalSummary> list(@PathVariable String agentId, HttpServletRequest request,
            @ModelAttribute Filters filters) {
        GoalAccess access = GoalAccess.from(request, agentId, policy);
        return goals.query(filters.query(agentId), access.scope("list"));
    }

    /**
     * Request filters shared by both read endpoints. The agent and access scope come from the request path
     * and authenticated subject.
     *
     * @param sessionId identifier of the conversation
     * @param userId optional user filter
     * @param status comma-separated goal statuses
     * @param closedFrom optional lower bound on the closing time
     * @param closedTo optional upper bound on the closing time
     */
    public record Filters(@BindParam("session_id") String sessionId, @BindParam("user_id") String userId,
            String status, @BindParam("closed_from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedFrom, @BindParam("closed_to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant closedTo) {
        private GoalQuery query(String agentId) {
            if (closedFrom != null && closedTo != null && closedFrom.isAfter(closedTo)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "closed_from must not exceed closed_to");
            }
            try {
                List<GoalStatus> statuses = status == null || status.isBlank() ? List.of()
                        : Arrays.stream(status.split(",", -1)).map(String::trim).map(GoalStatus::valueOf).toList();
                return new GoalQuery(agentId, sessionId, userId, statuses, closedFrom, closedTo);
            } catch (IllegalArgumentException invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid goal status");
            }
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
     * @param filters optional query filters
     * @return statistics for the matching visible goals
     */
    @GetMapping(BASE + "/statistics")
    public GoalStatistics statistics(@PathVariable String agentId, HttpServletRequest request,
            @ModelAttribute Filters filters) {
        GoalAccess access = GoalAccess.from(request, agentId, policy);
        return goals.statistics(filters.query(agentId), access.scope("statistics"));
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
