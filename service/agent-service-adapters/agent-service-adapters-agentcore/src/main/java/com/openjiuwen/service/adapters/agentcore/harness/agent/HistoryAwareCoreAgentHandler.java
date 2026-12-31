/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.harness.rails.ExtensionConfig;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Seeds a newly created Core conversation from the persisted history carried by a request.
 *
 * <p>The handler restores prior turns into the Core context before delegating to the
 * runtime handler, so a resumed conversation continues with its earlier messages. It also
 * keeps an interruption raised during a synchronous resume visible to the stream bridge.
 *
 * @since 0.1.0
 */
public final class HistoryAwareCoreAgentHandler extends JiuwenCoreAgentHandler {
    private final DeepAgent agent;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Supplier<List<Map<String, Object>>> extensionConfig;

    /**
     * Creates a handler that restores history and registers no external services.
     *
     * @param agent the agent that owns the conversation to seed
     */
    public HistoryAwareCoreAgentHandler(DeepAgent agent) {
        this(agent, ExternalSvcAdapterRegistrar.noop());
    }

    /**
     * Creates a handler with an explicit external-service registrar.
     *
     * @param agent the agent that owns the conversation to seed
     * @param registrar process external-service registration
     */
    public HistoryAwareCoreAgentHandler(DeepAgent agent, ExternalSvcAdapterRegistrar registrar) {
        super(agent, registrar);
        this.agent = agent;
        this.extensionConfig = List::of;
    }

    /**
     * Creates a pool-owned agent without giving it ownership of the global Runner.
     *
     * @param agent independently owned agent and tools
     * @param lifecycle process owner, shared across pool generations
     */
    public HistoryAwareCoreAgentHandler(DeepAgent agent, PooledCoreRunnerLifecycle lifecycle) {
        this(agent, lifecycle, List::of);
    }

    /**
     * Creates a pool-owned agent whose rails can read the extension templates of its instance.
     *
     * @param agent independently owned agent and tools
     * @param lifecycle process owner, shared across pool generations
     * @param extensionConfig source of the extension templates, asked before every turn
     * @since 2026-12-29
     */
    public HistoryAwareCoreAgentHandler(DeepAgent agent, PooledCoreRunnerLifecycle lifecycle,
            Supplier<List<Map<String, Object>>> extensionConfig) {
        super(agent);
        this.agent = agent;
        this.extensionConfig = extensionConfig;
        boolean isAttached = false;
        try {
            lifecycle.attach(this);
            isAttached = true;
        } finally {
            if (!isAttached) {
                agent.close();
            }
        }
    }

    /**
     * Releases only this agent's tools; hosted Runner shutdown belongs to the process owner.
     */
    @Override
    public void stop() {
        if (closed.compareAndSet(false, true)) {
            try {
                agent.close();
            } finally {
                super.stop();
            }
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        restoreHistory(request);
        return super.query(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        restoreHistory(request);
        super.streamQuery(request, observer);
    }

    @Override
    protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
            List<StreamMode> streamModes) {
        if (inputs.get("query") instanceof InteractiveInput) {
            // Core 0.1.17's synchronous stream-resume wrapper restores its old
            // session snapshot after invoke, losing a newly raised interruption.
            // Invoke owns the current state; Rail events still use the resume bridge.
            return resumedOutput(executeAgent(inputs, session));
        }
        return super.executeAgentStreaming(ExtensionConfig.addTo(inputs, extensionConfig.get()), session, streamModes);
    }

    @Override
    protected Object executeAgent(Map<String, Object> inputs, Object session) {
        return super.executeAgent(ExtensionConfig.addTo(inputs, extensionConfig.get()), session);
    }

    static Iterator<Object> resumedOutput(Object result) {
        if (result instanceof Map<?, ?> map) {
            if ("interrupt".equals(map.get("result_type"))) {
                if (!(map.get("state") instanceof List<?> states) || states.isEmpty()) {
                    throw new IllegalStateException("Core resume returned an interruption without state");
                }
                // Preserve Runtime's typed notification for pool cleanup and
                // consumers that do not subscribe to the live Rail bridge.
                return new ArrayList<Object>(states).iterator();
            }
            if ("error".equals(map.get("result_type"))) {
                return List.<Object>of(new OutputSchema("error", 0, map)).iterator();
            }
        }
        return List.of(Objects.requireNonNull(result, "Core resume returned no result")).iterator();
    }

    synchronized void restoreHistory(ServeRequest request) {
        List<Map<String, Object>> messages = request.getMessages();
        String sessionId = request.getConversationId();
        if (sessionId == null || sessionId.isBlank() || messages == null || messages.size() < 2
                || request.getMetadata().containsKey("runtime.remoteToolResults")) {
            return;
        }
        if (!(agent.reactAgent() instanceof ReActAgent react)) {
            throw new IllegalStateException("Core runtime does not expose a restorable conversation");
        }
        ModelContext context = react.getContextEngine().getContext(null, sessionId);
        if (context != null && context.length() > 0) {
            return;
        }
        List<BaseMessage> history = new ArrayList<>();
        // Core consumes lastUserQuery separately; adding it here would duplicate the current turn.
        for (Map<String, Object> message : messages.subList(0, messages.size() - 1)) {
            String content = String.valueOf(message.getOrDefault("content", ""));
            // Roles other than user, assistant and tool are skipped: persisted history cannot replace the runtime
            // system prompt.
            switch (String.valueOf(message.get("role"))) {
                case "user" -> history.add(new UserMessage(content));
                case "assistant" -> {
                    AssistantMessage assistant = new AssistantMessage(content);
                    if (message.get("tool_calls") instanceof List<?> calls) {
                        assistant.setToolCallsRaw(calls);
                    }
                    if (message.get("reasoning_content") instanceof String reasoning) {
                        assistant.setReasoningContent(reasoning);
                    }
                    history.add(assistant);
                }
                case "tool" -> history.add(new ToolMessage(content,
                        String.valueOf(message.get("tool_call_id"))));
            }
        }
        if (context == null) {
            context = react.initContext(AgentSession.createAgentSession(sessionId, null, react.getCard()));
        }
        context.addMessages(history).toCompletableFuture().join();
    }
}
