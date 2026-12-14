/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.middleware.goal;

import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.service.spec.goal.GoalService;

/**
 * Makes Core keep the state of the sessions of goals in the context of their goal.
 *
 * <p>Core has one checkpointer for a process. The one of {@link GoalContextCheckpointer} takes its
 * place and passes on everything that concerns no goal. Core replaces its checkpointer when a
 * Runner starts or stops, so {@link #keep()} is called before Core makes a session.
 *
 * @since 0.1.6
 */
public final class GoalContextCheckpointers {

    private static GoalContextCheckpointer installed;

    private GoalContextCheckpointers() {
    }

    /**
     * Makes the checkpointer of Core the one that keeps the state of the sessions of goals in the
     * context of their goal, as the given goal service keeps it. Calling it again is harmless. A
     * process may host more than one goal service: a goal is kept by the one that knows it.
     *
     * @param goalService manages the contexts of goals
     */
    public static synchronized void use(GoalService goalService) {
        Checkpointer current = CheckpointerFactory.getCheckpointer();
        if (current instanceof GoalContextCheckpointer) {
            ((GoalContextCheckpointer) current).keepIn(goalService);
            installed = (GoalContextCheckpointer) current;
            return;
        }
        if (installed == null) {
            installed = new GoalContextCheckpointer(current == null ? CheckpointerFactory.defaultInMemoryCheckpointer()
                    : current);
        }
        installed.keepIn(goalService);
        installed.useForOtherSessions(current == null ? CheckpointerFactory.defaultInMemoryCheckpointer() : current);
        CheckpointerFactory.setDefaultCheckpointer(installed);
    }

    /**
     * Puts the checkpointer of goals back in place when Core replaced the checkpointer of the
     * process in the meantime. Does nothing until {@link #use(GoalService)} was called.
     */
    public static synchronized void keep() {
        GoalContextCheckpointer checkpointer = installed;
        if (checkpointer == null) {
            return;
        }
        Checkpointer current = CheckpointerFactory.getCheckpointer();
        if (current == checkpointer) {
            return;
        }
        // What Core put in place is what it uses now for sessions that belong to no goal.
        checkpointer.useForOtherSessions(current == null ? CheckpointerFactory.defaultInMemoryCheckpointer() : current);
        CheckpointerFactory.setDefaultCheckpointer(checkpointer);
    }
}
