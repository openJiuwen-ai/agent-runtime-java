/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalResumeInfo;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.goal.GoalValidationException;
import com.openjiuwen.service.spec.goal.GoalWaitReason;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;

/** Projects committed transitions to the scheduler, shared history and protocol events. */
final class GoalTransitions {
    private static final Logger log = LoggerFactory.getLogger(GoalTransitions.class);

    private final GoalService goals;
    private final SessionRecords sessions;
    private final Runnable unsubscribe;

    GoalTransitions(GoalService goals, SessionRecords sessions, Registry registry, Consumer<GoalRecord> schedule) {
        this.goals = goals;
        this.sessions = sessions;
        unsubscribe = goals == null ? () -> { } : goals.observeState(context -> {
            GoalRecord record = registry.goal(context.getGoalId());
            if (record != null) {
                publish(record, context, false);
                if (context.getStatus().isFinal() && record.requestClose()) {
                    schedule.accept(record);
                }
            }
        });
    }

    void close() {
        unsubscribe.run();
    }

    // Creation precedes registration. Attach the live subscriber before emitting CREATED.
    void created(GoalRecord record) {
        publish(record, goals.read(record.goalId()), true);
    }

    boolean reconcile(GoalRecord record) {
        try {
            GoalContext current = goals.read(record.goalId());
            publish(record, current, false);
            return current.getStatus().isFinal();
        } catch (GoalNotFoundException missing) {
            return true;
        }
    }

    void pauseRemote(GoalRecord record) {
        // WAITING must pass through ACTIVE before a business suspension.
        sync(record, GoalStatus.ACTIVE, null);
        GoalContext goal = goals.read(record.goalId());
        goal.setStatus(GoalStatus.SUSPENDED);
        goal.setSuspendReason(GoalSuspendReason.USER_PAUSED);
        publish(record, goals.commit(goal), false);
    }

    void sync(GoalRecord record, GoalStatus status, GoalWaitReason reason) {
        if (!record.hasGoal()) {
            return;
        }
        try {
            GoalContext context = goals.read(record.goalId());
            GoalResumeInfo info = context.getResumeInfo();
            String operation = record.remoteOrigin() == null ? null : record.operationId();
            boolean isOperationChanged = !java.util.Objects.equals(operation, info.operationId());
            if (isOperationChanged) {
                context.setResumeInfo(new GoalResumeInfo(info.pendingTodoId(), info.pendingInteractionId(),
                        operation, info.continuation(), info.answers()));
            }
            if (!isOperationChanged && context.getStatus() == status
                    && java.util.Objects.equals(context.getWaitReason(), reason)) {
                return;
            }
            context.setStatus(status);
            context.setWaitReason(reason);
            publish(record, goals.commit(context), false);
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            // The agent put the goal aside or closed it meanwhile; its state stands.
            log.debug("State of the goal was not changed to {} goalId={} reason={}", status, record.goalId(),
                    rejected.getMessage());
        }
    }

    private void publish(GoalRecord record, GoalContext context, boolean isCreated) {
        if (!record.observe(context)) {
            return;
        }
        GoalStateChange.Kind kind;
        if (isCreated) {
            kind = GoalStateChange.Kind.CREATED;
        } else {
            kind = switch (context.getStatus()) {
                case WAITING -> GoalStateChange.Kind.WAITING;
                case SUSPENDED -> GoalStateChange.Kind.SUSPENDED;
                case CLOSED -> GoalStateChange.Kind.CLOSED;
                default -> GoalStateChange.Kind.RESUMED;
            };
        }
        // How the goal stands is part of what all goals of the session share.
        sessions.goal(record, context, null);
        record.events().emit(record.currentRunId(), record.currentMessageId(), EventType.GOAL_STATE,
                new GoalStateChange(context.getGoalId(), kind, context.getDescription(), context.getWaitReason(),
                        context.getSuspendReason(), context.getOutcome(), context.getCloseReason(),
                        context.getConclusionDescription()));
    }
}
