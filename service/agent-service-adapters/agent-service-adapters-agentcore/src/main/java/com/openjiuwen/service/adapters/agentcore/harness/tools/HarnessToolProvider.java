/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.List;

/**
 * Supplies one deterministic, independently testable family of agent tools.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package,
 * where it is named {@code SwarmToolProvider}.
 *
 * @since 2026-12-21
 */
public interface HarnessToolProvider {
    /**
     * Stable provider identifier used for diagnostics and duplicate detection.
     *
     * @return the provider id
     */
    String id();

    /**
     * Assembly order. Lower values are assembled first.
     *
     * @return the order value
     */
    default int order() {
        return 100;
    }

    /**
     * Build the tools for one agent workspace.
     *
     * @param context the construction context of the workspace
     * @return the tools, possibly empty when the provider's runtime is not bound
     */
    List<Tool> createTools(HarnessToolContext context);
}
