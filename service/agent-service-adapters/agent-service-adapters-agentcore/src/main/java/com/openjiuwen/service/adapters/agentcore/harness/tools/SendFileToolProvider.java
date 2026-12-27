/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.List;

/**
 * Project-bound file delivery for the single-agent runtime.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 *
 * @since 2026-12-21
 */
public final class SendFileToolProvider implements HarnessToolProvider {
    @Override
    public String id() {
        return "harness.send_file";
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        return new SendFileToolkit(context.workspaceRoot()).getTools();
    }
}
