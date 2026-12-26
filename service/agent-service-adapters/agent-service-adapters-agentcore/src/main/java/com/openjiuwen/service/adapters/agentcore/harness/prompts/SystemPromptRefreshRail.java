/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import java.util.ArrayList;
import java.util.List;

/**
 * Renders the system prompt again after the other rails have contributed their sections.
 *
 * <p>agent-core renders the prompt into the request before it fires {@code beforeModelCall}, and it drops the sections
 * of the rails when an invocation starts. Without this rail the first model call of every turn therefore lacks the
 * skill list, the runtime state and the response rules, and each later call carries the sections of the call before it.
 *
 * <p>The rail replaces the text of the leading system message, which agent-core creates from the same prompt builder.
 * All other messages stay as the other rails left them. A rail that wants to change the system prompt must add a
 * section to the prompt builder; an edit of the leading system message itself is overwritten.
 *
 * @since 2026-12-23
 */
public final class SystemPromptRefreshRail extends DeepAgentRail {

    /**
     * Returns the lowest priority there is. Rails run from the highest priority to the lowest, so this one runs last,
     * wherever it stands in the list of rails and whatever priorities the others have.
     *
     * @return {@link Integer#MIN_VALUE}
     */
    @Override
    public int priority() {
        return Integer.MIN_VALUE;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        if (context == null || !(context.getAgent() instanceof ReActAgent agent)
                || !(context.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        String prompt = agent.getSystemPromptBuilder().build();
        if (prompt.isBlank()) {
            return;
        }
        List<Object> messages = new ArrayList<>(inputs.getMessages() == null ? List.of() : inputs.getMessages());
        SystemMessage refreshed = new SystemMessage(prompt);
        if (!messages.isEmpty() && messages.get(0) instanceof SystemMessage) {
            messages.set(0, refreshed);
        } else {
            messages.add(0, refreshed);
        }
        inputs.setMessages(messages);
    }
}
