/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

/**
 * Injects the stable input description and final-response contract before every model call.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent/prompt}
 * package. The section name is unchanged: it is part of the model request, not a module or package name.
 *
 * @since 2026-12-21
 */
public final class ResponsePromptRail extends DeepAgentRail {
    /** Name of the system-prompt section this rail owns. */
    static final String MESSAGE_NAME = "jiuwenswarm.response";

    @Override
    public int priority() {
        return 6;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        PromptMessageSupport.replaceSystemSection(context, MESSAGE_NAME, HarnessPromptTemplates.responseRules());
    }
}
