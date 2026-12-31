/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.goal;

import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalTodo;
import com.openjiuwen.service.spec.goal.GoalViolation;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Rules a goal context must follow.
 *
 * <p>There are two kinds of rules. Structural rules check the content of a context. State rules
 * check that a change from one state to another is allowed. Neither looks at business content.
 *
 * @since 0.1.6
 */
final class GoalRules {
    private static final Set<GoalStatus> FROM_ACTIVE = EnumSet.of(GoalStatus.ACTIVE, GoalStatus.WAITING,
            GoalStatus.SUSPENDED, GoalStatus.CLOSED);
    private static final Set<GoalStatus> FROM_WAITING = EnumSet.of(GoalStatus.WAITING, GoalStatus.ACTIVE,
            GoalStatus.CLOSED);
    private static final Set<GoalStatus> FROM_SUSPENDED = EnumSet.of(GoalStatus.SUSPENDED, GoalStatus.ACTIVE,
            GoalStatus.WAITING,
            GoalStatus.CLOSED);
    private static final Set<GoalStatus> FROM_CLOSED = EnumSet.noneOf(GoalStatus.class);

    private GoalRules() {
    }

    /**
     * Checks the structure of a context.
     *
     * @param context context to check
     * @return the violations found; empty when the structure is valid
     */
    static List<GoalViolation> checkStructure(GoalContext context) {
        List<GoalViolation> violations = new ArrayList<>();
        if (context.getStatus() == null) {
            violations.add(GoalViolation.required("status", "status is required"));
        }
        if (context.getStatus() == GoalStatus.WAITING && context.getWaitReason() == null) {
            violations.add(GoalViolation.required("waitReason", "a waiting goal must say why it waits"));
        }
        if (context.getStatus() == GoalStatus.SUSPENDED && context.getSuspendReason() == null) {
            violations.add(GoalViolation.required("suspendReason", "a suspended goal must say why"));
        }
        if (context.getStatus() == GoalStatus.CLOSED) {
            if (context.getOutcome() == null) {
                violations.add(GoalViolation.required("outcome", "a closed goal must have an outcome"));
            }
            if (context.getCloseReason() == null) {
                violations.add(GoalViolation.required("closeReason", "a closed goal must have a close reason"));
            }
        }
        checkPlans(context.getPlans(), violations);
        return violations;
    }

    /**
     * Checks whether a goal may move from one state to another.
     *
     * @param from state the goal is in
     * @param to state the goal is to move to
     * @param violations destination for any state transition error
     */
    static void checkStateChange(GoalStatus from, GoalStatus to, List<GoalViolation> violations) {
        if (to == null) {
            violations.add(GoalViolation.stateChange("the new state is missing"));
            return;
        }
        if (from == GoalStatus.CLOSED) {
            violations.add(GoalViolation.stateChange("a closed goal cannot change"));
            return;
        }
        boolean isAllowed;
        if (from == GoalStatus.ACTIVE) {
            isAllowed = FROM_ACTIVE.contains(to);
        } else if (from == GoalStatus.WAITING) {
            isAllowed = FROM_WAITING.contains(to);
        } else if (from == GoalStatus.SUSPENDED) {
            isAllowed = FROM_SUSPENDED.contains(to);
        } else {
            isAllowed = FROM_CLOSED.contains(to);
        }
        if (!isAllowed) {
            violations.add(GoalViolation.stateChange("a goal cannot move from " + from + " to " + to));
        }
    }

    private static void checkPlans(List<GoalPlan> plans, List<GoalViolation> violations) {
        int expectedVersion = 1;
        for (GoalPlan plan : plans) {
            if (plan.version() != expectedVersion) {
                violations.add(GoalViolation.invalid("plans", "plan versions must increase by one; expected "
                        + expectedVersion + " but found " + plan.version()));
            }
            expectedVersion = plan.version() + 1;
            Set<String> todoIds = new HashSet<>();
            for (GoalTodo todo : plan.todos()) {
                if (!todoIds.add(todo.todoId())) {
                    violations.add(GoalViolation.invalid("plans", "todo " + todo.todoId() + " appears twice in plan "
                            + "version " + plan.version()));
                }
            }
        }
    }

    /**
     * Outcomes that count as achieved in the achievement rate.
     *
     * @param outcome reported outcome
     * @return whether the outcome is achieved or partially achieved
     */
    static boolean isAchieved(GoalOutcome outcome) {
        return outcome == GoalOutcome.ACHIEVED || outcome == GoalOutcome.PARTIAL;
    }
}
