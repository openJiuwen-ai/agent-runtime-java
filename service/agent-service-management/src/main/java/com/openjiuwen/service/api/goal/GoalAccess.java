/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.api.goal;

import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/** Per-request visibility. A request filter can narrow this set, never extend it. */
record GoalAccess(TrustedSubject subject, String agentId, FineGrainedAuthorizer policy) {
    static GoalAccess from(HttpServletRequest request, String agent, FineGrainedAuthorizer policy) {
        TrustedSubject caller = EntryAccess.subject(request.getAttribute(EntryAccess.SUBJECT),
                request.getUserPrincipal())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return new GoalAccess(caller, agent, policy);
    }

    Predicate<GoalContext> scope(String action) {
        if (!EntryAccess.allowed(policy, subject, "goal", action, Map.of("agentId", agentId))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return this::visible;
    }

    boolean visible(GoalContext goal) {
        return agentId.equals(goal.getAgentId()) && subject.userId().equals(goal.getUserId())
                && Objects.equals(subject.tenantId(), goal.getTenantId())
                && Objects.equals(subject.spaceId(), goal.getSpaceId())
                && Objects.equals(subject.projectId(), goal.getProjectId())
                && EntryAccess.allowed(policy, subject, "goal", "read",
                        Map.of("agentId", agentId, "goalId", goal.getGoalId(), "sessionId", goal.getSessionId()));
    }
}
