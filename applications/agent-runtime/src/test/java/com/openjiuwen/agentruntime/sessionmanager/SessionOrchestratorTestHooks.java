/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

/**
 * Test-only access to package-private {@link SessionOrchestrator} knobs for tests outside this package.
 *
 * <p>Mirrors the Python tests' {@code monkeypatch.setattr(sm_orch_module, "ROUTE_BUDGET_MARGIN_SEC", ...)}, which
 * {@code session_manager/orchestrator.py} reads at call time.
 */
public final class SessionOrchestratorTestHooks {

    private SessionOrchestratorTestHooks() {
    }

    /**
     * Sets the route total budget margin (seconds) of one orchestrator.
     *
     * @param orchestrator orchestrator under test
     * @param seconds margin added to {@code ready_timeout}
     */
    public static void setRouteBudgetMarginSec(SessionOrchestrator orchestrator, double seconds) {
        orchestrator.routeBudgetMarginSec = seconds;
    }
}
