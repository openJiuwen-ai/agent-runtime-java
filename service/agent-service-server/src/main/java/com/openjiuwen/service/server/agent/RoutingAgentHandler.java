/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryLifecyclePort;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Process-wide {@link AgentHandler} that the service SDK's orchestrator talks to.
 *
 * <p>The SDK's orchestrator is built around one handler per process, while this instance builds one agent per
 * chat request because the model and the workspace are session state that is only known when the request
 * arrives. This handler reconciles the two: it is the singleton the orchestrator injects, and for every request
 * it resolves the per-request handler from the request itself and forwards to it.
 *
 * <p>The per-request handler is acquired in {@link #prepareTask(ServeRequest)} and released in
 * {@link #completeTask(Optional)}, which the orchestrator calls once in a {@code finally} block. That is the
 * lifecycle contract of the history-aware handler (stop the agent when the request ends, keep the process-wide
 * Runner), so the release does not depend on the execution reaching its own end.
 *
 * <p>Dispatch by conversation is table based rather than thread based: the SDK may drive one request from more
 * than one thread (the stream is pumped by an executor), so the handler acquired for a conversation is kept
 * under its conversation id and every forwarded call looks it up again.
 *
 * @since 2026-12-18
 */
public final class RoutingAgentHandler implements AgentHandler {
    private static final Logger log = LoggerFactory.getLogger(RoutingAgentHandler.class);

    private final EquippedFactory factory;
    private final MemoryLifecyclePort memoryProvider;
    private final Map<String, AgentHandler> active = new ConcurrentHashMap<>();

    /**
     * The thread that builds or runs the agent of a conversation. {@link #interrupt(String)} interrupts it inside an
     * atomic operation on its entry, so once the entry is removed no interrupt can hit the thread any more; it may
     * already work for another request then.
     */
    private final ConcurrentHashMap<String, Thread> runners = new ConcurrentHashMap<>();
    private final Map<String, Binding> bound = new ConcurrentHashMap<>();

    /**
     * Creates the routing handler.
     *
     * @param factory builds the handler of one request from the bound model
     */
    public RoutingAgentHandler(ModelBoundFactory factory) {
        this((profile, equipment, request) -> factory.build(profile, request));
    }

    /**
     * Creates the routing handler for agents that use skills and MCP servers.
     *
     * @param factory builds the handler of one request from the bound model and equipment
     */
    public RoutingAgentHandler(EquippedFactory factory) {
        this(factory, null, null);
    }

    /**
     * Creates the routing handler with the request-time settings fingerprint used by the pooled turn factory.
     *
     * @param factory             builds the handler of one request
     * @param settingsFingerprint supplies the settings fingerprint of a request
     */
    public RoutingAgentHandler(EquippedFactory factory, Function<ServeRequest, String> settingsFingerprint) {
        this(factory, null, settingsFingerprint);
    }

    /**
     * Creates the routing handler with request-scoped memory lifecycle support.
     *
     * @param factory        builds the handler of one request
     * @param memoryProvider memory lifecycle port, or {@code null}
     */
    public RoutingAgentHandler(EquippedFactory factory, MemoryLifecyclePort memoryProvider) {
        this(factory, memoryProvider, null);
    }

    /**
     * Creates the routing handler with both request-scoped memory and the pooled-agent settings fingerprint.
     *
     * @param factory             builds the handler of one request
     * @param memoryProvider      memory lifecycle port, or {@code null}
     * @param settingsFingerprint supplies the settings fingerprint of a request
     */
    public RoutingAgentHandler(EquippedFactory factory, MemoryLifecyclePort memoryProvider,
                               Function<ServeRequest, String> settingsFingerprint) {
        this.factory = factory;
        this.memoryProvider = memoryProvider;
    }

    /**
     * Executes a generic memory tool against the process memory provider.
     *
     * @param toolName memory tool name
     * @param args     tool arguments
     * @param request  request carrying the trusted memory scope
     * @return JSON-shaped result
     */
    public Map<String, Object> executeMemoryTool(String toolName, Map<String, Object> args,
                                                 ServeRequest request) {
        if (memoryProvider == null) {
            return Map.of("success", false,
                    "error", Map.of("code", "MEMORY_TOOL_UNAVAILABLE", "message", "memory provider unavailable"));
        }
        return memoryProvider.executeTool(toolName, args, request == null || request.getMetadata() == null
                ? Map.of() : request.getMetadata());
    }

    /**
     * Builds the handler that runs one request.
     */
    @FunctionalInterface
    public interface RequestHandlerFactory {
        /**
         * Builds a handler for one request. Called once per request, before the first forwarded call.
         *
         * @param request the request about to be processed
         * @return a handler that has not been started
         */
        AgentHandler build(ServeRequest request);
    }

    /**
     * Builds the handler of one request from the model the request resolved to.
     */
    @FunctionalInterface
    public interface ModelBoundFactory {
        /**
         * Builds a handler for one request.
         *
         * @param profile the model the request was bound to
         * @param request the request about to be processed
         * @return a handler that has not been started
         */
        AgentHandler build(ModelProfile profile, ServeRequest request);
    }

    /**
     * Builds the handler of one request from the model and the equipment the request resolved to.
     */
    @FunctionalInterface
    public interface EquippedFactory {
        /**
         * Builds a handler for one request. A failure must leave nothing acquired.
         *
         * @param profile   the model the request was bound to
         * @param equipment the skills and MCP servers the request was bound to
         * @param request   the request about to be processed
         * @return a handler that has not been started
         */
        AgentHandler build(ModelProfile profile, TurnEquipment equipment, ServeRequest request);
    }

    /**
     * What the E2A handler decided about an upcoming request.
     */
    private record Binding(ModelProfile profile, TurnEquipment equipment, Runnable onPrepared,
            BooleanSupplier isCancelled) {
    }

    /**
     * Announces the model of the request that is about to be served on a conversation.
     *
     * <p>The E2A handler resolves the model before it hands the request to the orchestrator, because the model
     * also selects the event mapper. The orchestrator then calls {@link #prepareTask(ServeRequest)}, which
     * consumes the binding to build the agent. A binding is single use: it is removed as soon as it is read.
     *
     * @param profile        the resolved model
     * @param conversationId the conversation of the upcoming request
     */
    public void bind(ModelProfile profile, String conversationId) {
        bind(profile, TurnEquipment.NONE, () -> {
        }, () -> false, conversationId);
    }

    /**
     * Announces the model and the equipment of the request that is about to be served on a conversation. Like the
     * model, the equipment is single use.
     *
     * @param profile        the resolved model
     * @param equipment      the skills and MCP servers of the turn
     * @param onPrepared     runs once the agent of the request is built, which includes that its MCP servers are
     *                       connected; it does not run when the build fails. A failure of this callback fails
     *                       the request
     * @param isCancelled    whether the request was cancelled. It must turn true before {@link #interrupt(String)}
     *                       is called: an interrupt that comes before the build has started finds no thread, and
     *                       this tells the build not to start
     * @param conversationId the conversation of the upcoming request
     */
    void bind(ModelProfile profile, TurnEquipment equipment, Runnable onPrepared, BooleanSupplier isCancelled,
              String conversationId) {
        bound.put(conversationId, new Binding(profile, equipment, onPrepared, isCancelled));
    }

    /**
     * Builds the agent of a request. {@link #interrupt(String)} reaches the build, because connecting an MCP server can
     * take long.
     *
     * @param request the request about to be processed
     * @return the token that releases the agent
     * @throws CancellationException when the request was cancelled before its agent was ready
     */
    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        String conversationId = conversationId(request);
        Binding binding = bound.remove(conversationId);
        if (binding == null) {
            throw new IllegalStateException("No model is bound for conversation: " + conversationId);
        }
        AgentHandler handler = build(conversationId, binding, request);
        if (memoryProvider != null) {
            handler = new TenantMemoryLifecycleHandler(handler, memoryProvider);
        }
        AgentHandler previous = active.putIfAbsent(conversationId, handler);
        if (previous != null) {
            discardQuietly(handler);
            throw new IllegalStateException("Conversation is already being processed: " + conversationId);
        }
        boolean isPrepared = false;
        try {
            binding.onPrepared().run();
            isPrepared = true;
        } finally {
            // Without a token the orchestrator does not call completeTask, so the agent is released here.
            if (!isPrepared && active.remove(conversationId, handler)) {
                discardQuietly(handler);
            }
        }
        return Optional.of(conversationId);
    }

    private AgentHandler build(String conversationId, Binding binding, ServeRequest request) {
        startRunner(conversationId);
        AgentHandler handler = null;
        RuntimeException failure = null;
        boolean isStopped = false;
        try {
            // Checked after the thread is known: a cancel is seen either here or by the interrupt.
            isStopped = binding.isCancelled().getAsBoolean();
            if (!isStopped) {
                handler = factory.build(binding.profile(), binding.equipment(), request);
            }
        } catch (RuntimeException error) {
            failure = error;
        } finally {
            runners.remove(conversationId, Thread.currentThread());
        }
        // Reading the flag also clears it: what follows on this thread writes files, which an interrupt would break.
        boolean isInterrupted = Thread.interrupted();
        if (isStopped || isInterrupted || binding.isCancelled().getAsBoolean()) {
            if (handler != null) {
                discardQuietly(handler);
            }
            CancellationException cancelled = new CancellationException(
                    "The request was cancelled before its agent was ready");
            cancelled.initCause(failure);
            throw cancelled;
        }
        if (failure != null) {
            throw failure;
        }
        return handler;
    }

    private void startRunner(String conversationId) {
        if (runners.putIfAbsent(conversationId, Thread.currentThread()) != null) {
            throw new IllegalStateException("Conversation is already being served by another thread: "
                    + conversationId);
        }
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        taskToken.filter(String.class::isInstance).map(String.class::cast).ifPresent(conversationId -> {
            runners.remove(conversationId);
            AgentHandler handler = active.remove(conversationId);
            if (handler != null) {
                discardQuietly(handler);
            }
        });
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        return require(request).query(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        String conversationId = conversationId(request);
        AgentHandler handler = require(request);
        startRunner(conversationId);
        try {
            // An interrupt between the build and this point found no thread to stop.
            if (!observer.isCancelled()) {
                handler.streamQuery(request, observer);
            }
        } finally {
            runners.remove(conversationId, Thread.currentThread());
        }
    }

    @Override
    public void clearSession(String conversationId) {
        AgentHandler handler = active.get(conversationId);
        if (handler != null) {
            handler.clearSession(conversationId);
        }
    }

    @Override
    public boolean supportsSessionOperations() {
        return false;
    }

    /**
     * Interrupts the thread that builds or runs the agent of the conversation, without waiting for the execution to
     * end.
     *
     * <p>Cancelling the stream, which the SDK does before it notifies the interrupt handlers, only stops the
     * frames from reaching the client; the model loop would keep running and spending tokens until it ends on
     * its own. Interrupting the thread that runs the loop is what makes it stop. The agent is not closed here:
     * closing stays with {@link #completeTask(Optional)}, which the orchestrator calls once the loop has
     * unwound, so resources are released exactly once and never while they are still in use.
     *
     * @param conversationId conversation to interrupt
     * @return whether an agent was being built or running for the conversation
     */
    public boolean interrupt(String conversationId) {
        Thread interrupted = runners.computeIfPresent(conversationId, (id, runner) -> {
            runner.interrupt();
            return runner;
        });
        if (interrupted == null) {
            return false;
        }
        log.info("Interrupted the agent of conversation {}", conversationId);
        return true;
    }

    /**
     * Interrupts every execution that is running, except those of the excluded sessions. The process closing
     * is the event that cancels everything at once.
     *
     * @param reason            why the work is cancelled
     * @param excludeSessionIds sessions whose execution must keep running, {@code null} for none
     * @return how many executions were interrupted
     */
    public int cancelAllInflightWork(String reason, Set<String> excludeSessionIds) {
        Set<String> excluded = excludeSessionIds == null ? Set.of() : Set.copyOf(excludeSessionIds);
        int cancelled = 0;
        for (Map.Entry<String, Thread> entry : runners.entrySet()) {
            if (!excluded.contains(entry.getKey())) {
                entry.getValue().interrupt();
                cancelled++;
            }
        }
        if (cancelled > 0) {
            log.info("Cancelled {} execution(s): {}", cancelled, reason);
        }
        return cancelled;
    }

    /**
     * Cancels every execution before the process closes; the pool then releases the agents.
     */
    public void close() {
        cancelAllInflightWork("[runtime close] ", null);
    }

    private AgentHandler require(ServeRequest request) {
        AgentHandler handler = active.get(conversationId(request));
        if (handler == null) {
            throw new IllegalStateException("No agent is prepared for conversation: " + conversationId(request));
        }
        return handler;
    }

    private static String conversationId(ServeRequest request) {
        String conversationId = request.getConversationId();
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversation_id is required");
        }
        return conversationId;
    }

    private static void discardQuietly(AgentHandler handler) {
        try {
            handler.stop();
        } catch (RuntimeException error) {
            log.warn("Stopping the request agent failed: {}", error.getMessage());
        }
    }
}
