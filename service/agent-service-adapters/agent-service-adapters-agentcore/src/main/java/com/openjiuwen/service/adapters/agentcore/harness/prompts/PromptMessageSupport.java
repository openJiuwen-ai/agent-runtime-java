/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Replaces one named section of the system prompt before a model call.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent/prompt}
 * package.
 */
final class PromptMessageSupport {
    private static final int SECTION_ORDER = 5;

    private PromptMessageSupport() {
    }

    /**
     * Replace the section named {@code name} with {@code content}, in both supported languages.
     *
     * <p>The section is replaced on the agent's prompt builder. {@link SystemPromptRefreshRail} renders the builder
     * into the request once every rail has run. When the callback does not expose the agent, the request messages
     * are edited as a fallback.
     *
     * @param context the model-call callback
     * @param name the section name
     * @param content the section text
     */
    static void replaceSystemSection(AgentCallbackContext context, String name, String content) {
        if (context != null && context.getAgent() instanceof ReActAgent agent) {
            var builder = agent.getSystemPromptBuilder();
            builder.removeSection(name);
            builder.addSection(new PromptSection(name, Map.of("cn", content, "en", content), SECTION_ORDER));
            return;
        }
        if (context == null || !(context.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> messages = new ArrayList<>(inputs.getMessages() == null ? List.of() : inputs.getMessages());
        messages.removeIf(message -> message instanceof SystemMessage system && name.equals(system.getName()));
        messages.add(0, new SystemMessage(content, name));
        inputs.setMessages(messages);
    }

    /**
     * Removes the section named {@code name} from the system prompt.
     *
     * @param context the model-call callback
     * @param name the section name
     */
    static void clearSystemSection(AgentCallbackContext context, String name) {
        if (context != null && context.getAgent() instanceof ReActAgent agent) {
            agent.getSystemPromptBuilder().removeSection(name);
            return;
        }
        if (context == null || !(context.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> messages = new ArrayList<>(inputs.getMessages() == null ? List.of() : inputs.getMessages());
        messages.removeIf(message -> message instanceof SystemMessage system && name.equals(system.getName()));
        inputs.setMessages(messages);
    }
}
