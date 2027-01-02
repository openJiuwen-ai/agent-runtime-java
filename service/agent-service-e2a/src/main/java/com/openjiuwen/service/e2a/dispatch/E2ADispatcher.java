/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Routes each request to its handler and owns the in-flight bookkeeping.
 *
 * <p>The dispatcher is the only place where the RPC name is interpreted. Both transports call
 * {@link #dispatch}, so the routing, the fallback for unknown methods and the session rules are the same for
 * WebSocket and HTTP (design D6, invariant I8).
 *
 * <p>Unary RPCs run on the calling thread, except those of {@link CallPools}, which may answer after {@link #dispatch}
 * has returned. A chat request is registered first, then handed to
 * the handler with a channel that keeps frame order; the handler ends the exchange by closing the channel.
 *
 * @since 2026-12-18
 */
public final class E2ADispatcher {
    private static final Logger log = LoggerFactory.getLogger(E2ADispatcher.class);

    private final E2ARequestHandler handler;
    private final Executor senderExecutor;
    private final Function<CallPools.Kind, Executor> pools;
    private final InFlightRegistry registry = new InFlightRegistry();
    private final AtomicBoolean isTerminated = new AtomicBoolean();

    /**
     * Create a dispatcher.
     *
     * @param handler        the handler of the eight RPCs; its handling of the session permission RPCs is optional
     * @param senderExecutor executor used to write streamed frames, null to write on the calling thread
     */
    public E2ADispatcher(E2ARequestHandler handler, Executor senderExecutor) {
        this(kind -> null, handler, senderExecutor);
    }

    /**
     * Create a dispatcher that runs slow calls on their own executor.
     *
     * @param handler        the handler of the RPCs
     * @param senderExecutor executor used to write streamed frames, null to write on the calling thread
     * @param slowExecutor executor that runs all calls of {@link CallPools}, null to run them on the calling thread
     */
    public E2ADispatcher(E2ARequestHandler handler, Executor senderExecutor, Executor slowExecutor) {
        this(kind -> slowExecutor, handler, senderExecutor);
    }

    private E2ADispatcher(Function<CallPools.Kind, Executor> pools, E2ARequestHandler handler,
            Executor senderExecutor) {
        this.handler = handler;
        this.senderExecutor = senderExecutor;
        this.pools = pools;
    }

    /**
     * Create a dispatcher that runs each kind of slow call on the executor of that kind.
     *
     * @param handler the handler of the RPCs
     * @param senderExecutor executor used to write streamed frames, null to write on the calling thread
     * @param pools executor of each kind, null for a kind that runs on the calling thread
     * @return the dispatcher
     */
    static E2ADispatcher withPools(E2ARequestHandler handler, Executor senderExecutor,
            Function<CallPools.Kind, Executor> pools) {
        return new E2ADispatcher(pools, handler, senderExecutor);
    }

    /**
     * Route one request. The channel is closed behind the last frame of the answer; for a call of {@link CallPools}
     * that can happen after this method has returned.
     *
     * @param request      the request context
     * @param channel      the channel to answer on
     * @param connectionId id of the connection the request arrived on
     */
    public void dispatch(E2ARequestContext request, ResponseChannel channel, String connectionId) {
        String method = request.method() == null ? "" : request.method();
        Executor executor = CallPools.Kind.of(method).map(pools).orElse(null);
        if (executor == null || isTerminated.get()) {
            route(method, request, channel, connectionId);
            return;
        }
        try {
            executor.execute(() -> route(method, request, channel, connectionId));
        } catch (RejectedExecutionException rejected) {
            log.warn("pool of the call saturated, method={} request_id={}", method, request.requestId());
            fail(channel, request, E2AConstants.CODE_SERVER_BUSY, "too many requests in flight");
        }
    }

    private void route(String method, E2ARequestContext request, ResponseChannel channel, String connectionId) {
        // Checked here as well for a slow call that waited in the queue while the server began to shut down.
        if (isTerminated.get()) {
            fail(channel, request, E2AConstants.CODE_AGENT_EXECUTION_ERROR, "server is shutting down");
            return;
        }
        try {
            switch (method) {
                case "session.create" -> unary(channel, request, handler.createSession(request));
                case "session.list" -> unary(channel, request, handler.listSessions(request));
                case "session.get_metadata" -> unary(channel, request, handler.getSession(request));
                case "session.rename" -> unary(channel, request, handler.renameSession(request));
                case "session.pin" -> unary(channel, request, handler.pinSession(request));
                case "session.delete" -> unary(channel, request, handler.deleteSession(request));
                case "history.get" -> history(channel, request);
                case "chat.interrupt" -> interrupt(request, channel);
                case "session.permission.get" -> unary(channel, request, handler.getSessionPermission(request));
                case "session.permission.set" -> unary(channel, request, handler.setSessionPermission(request));
                case "session.selection.set" -> unary(channel, request, handler.setSessionSelection(request));
                case "config.get" -> unary(channel, request, handler.getConfig(request));
                case "config.set" -> unary(channel, request, handler.setConfig(request));
                case "config.save_all" -> unary(channel, request, handler.saveConfigAll(request));
                case "locale.get_conf" -> unary(channel, request, handler.getLocale(request));
                case "models.list" -> unary(channel, request, handler.listModels(request));
                case "models.get" -> unary(channel, request, handler.getModel(request));
                case "models.upsert" -> unary(channel, request, handler.upsertModel(request));
                case "config.validate_model" -> unary(channel, request, handler.validateModel(request));
                case "models.replace_all" -> unary(channel, request, handler.replaceModels(request));
                case "project.list" -> unary(channel, request, handler.listProjects(request));
                case "project.info" -> unary(channel, request, handler.getProject(request));
                case "project.get_sessions" -> unary(channel, request, handler.listProjectSessions(request));
                case "project.get_cron_sessions" -> unary(channel, request, handler.listProjectCronSessions(request));
                case "project.pinned_sessions" -> unary(channel, request, handler.listPinnedSessions(request));
                case "project.create" -> unary(channel, request, handler.createProject(request));
                case "project.rename" -> unary(channel, request, handler.renameProject(request));
                case "project.pin" -> unary(channel, request, handler.pinProject(request));
                case "project.remove" -> unary(channel, request, handler.removeProject(request));
                case "project.restore" -> unary(channel, request, handler.restoreProject(request));
                case "memory.portal.open" -> unary(channel, request, handler.openMemoryPortal(request));
                case "permissions.tools.get" -> unary(channel, request, handler.getPermissionTools(request));
                case "permissions.tools.set" -> unary(channel, request, handler.setPermissionTools(request));
                case "permissions.tools.update" -> unary(channel, request, handler.updatePermissionTool(request));
                case "permissions.tools.update_user" -> unary(channel, request,
                        handler.updateUserPermissionTool(request));
                case "permissions.tools.delete" -> unary(channel, request, handler.deletePermissionTool(request));
                case "permissions.rules.get" -> unary(channel, request, handler.getPermissionRules(request));
                case "permissions.rules.create" -> unary(channel, request, handler.createPermissionRule(request));
                case "permissions.rules.update" -> unary(channel, request, handler.updatePermissionRule(request));
                case "permissions.rules.delete" -> unary(channel, request, handler.deletePermissionRule(request));
                case "permissions.approval_overrides.get" -> unary(channel, request,
                        handler.getApprovalOverrides(request));
                case "permissions.approval_overrides.delete" -> unary(channel, request,
                        handler.deleteApprovalOverride(request));
                case "permissions.policy.get" -> unary(channel, request, handler.getPermissionPolicy(request));
                case "permissions.policy.set" -> unary(channel, request, handler.setPermissionPolicy(request));
                case "project.cron.resolve_binding" -> unary(channel, request,
                        handler.resolveCronProjectBinding(request));
                case "models.zen_entries" -> unary(channel, request, handler.zenEntries(request));
                case "cron.sessions.delete" -> unary(channel, request, handler.deleteCronSessions(request));
                case "history.append_record" -> unary(channel, request, handler.appendHistoryRecord(request));
                case "workspace.tree" -> unary(channel, request, handler.workspaceTree(request));
                case "agent_templates.list" -> unary(channel, request, handler.listAgentTemplates(request));
                case "agent_templates.show" -> unary(channel, request, handler.showAgentTemplate(request));
                case "agent_templates.file.list" -> unary(channel, request, handler.listAgentTemplateFiles(request));
                case "agent_templates.file.read" -> unary(channel, request, handler.readAgentTemplateFile(request));
                case "agent_templates.install" -> unary(channel, request, handler.installAgentTemplate(request));
                case "agent_templates.uninstall" -> unary(channel, request, handler.uninstallAgentTemplate(request));
                case "workspace.usage" -> unary(channel, request, handler.workspaceUsage(request));
                case "workspace.preview" -> unary(channel, request, handler.workspacePreview(request));
                case "workspace.entries.delete" -> unary(channel, request, handler.deleteWorkspaceEntries(request));
                case "workspace.download" -> unary(channel, request, handler.downloadWorkspaceEntry(request));
                case "chat.send" -> chat(request, channel, connectionId);
                // chat.user_answer / chat.resume continue a paused execution, which is exactly what chat()
                // does when the request carries the approval answers (isApprovalAnswer -> resume). Routing
                // them to the same flow keeps the HTTP ingress working without a second implementation.
                case "chat.user_answer", "chat.resume" -> chat(request, channel, connectionId);
                case "skills.list", "skills.get", "skills.files.list", "skills.files.get", "skills.toggle",
                        "skills.import_upload", "skills.import_local", "skills.uninstall", "skills.uninstall_batch",
                        "skills.versions.list", "plugin_packages.list" ->
                        unary(channel, request, handler.skills(request));
                case "skills.online_search.search", "skills.online_search.install", "skills.clawhub.get_token",
                        "skills.clawhub.set_token", "skills.clawhub.search", "skills.clawhub.download",
                        "skills.skillnet.search", "skills.skillnet.install", "skills.skillnet.install_status",
                        "skills.teamskillshub.info", "skills.teamskillshub.search", "skills.teamskillshub.install",
                        "skills.swarmskillshub.recommend", "skills.swarmskillshub.detail", "skills.source.providers",
                        "skills.source.search", "skills.source.install", "skills.updates.check", "skills.update",
                        "skills.create_from_knowledge", "skills.rebuild", "skills.rebuild_status" ->
                        unary(channel, request, handler.skills(request));
                case "mcp.list", "mcp.show", "mcp.register_custom", "mcp.connect", "mcp.cancel_connect",
                        "mcp.disconnect", "mcp.delete_custom", "mcp.uninstall", "mcp.save_credentials",
                        "mcp.install", "mcp.import_local", "mcp.sources.providers", "mcp.wait_auth",
                        "mcp.oauth.start", "command.mcp" ->
                        unary(channel, request, handler.mcp(request));
                default -> {
                    if (isScheduledMethod(method)) {
                        unary(channel, request, handler.handleScheduled(request));
                    } else {
                        fail(channel, request, E2AConstants.CODE_METHOD_NOT_FOUND,
                                "unknown method: " + method);
                    }
                }
            }
        } catch (RuntimeException error) {
            log.warn("request failed, method={} request_id={}", method, request.requestId(), error);
            fail(channel, request, E2AConstants.CODE_AGENT_EXECUTION_ERROR, error.getMessage());
        }
    }

    private static boolean isScheduledMethod(String method) {
        return method.startsWith("cron.job.") || "heartbeat.job".equals(method)
                || method.startsWith("heartbeat.job.");
    }

    private void unary(ResponseChannel channel, E2ARequestContext request, HandlerResult result) {
        if (result.isSuccess()) {
            channel.send(E2AResponse.complete(request.requestId(), result.getResult(), request.channel()));
            // The HTTP ingress waits for this close when the call ran on another thread.
            channel.close();
        } else {
            fail(channel, request, result.getCode(), result.getMessage(), result.getDetails());
        }
    }

    private void fail(ResponseChannel channel, E2ARequestContext request, String code, String message) {
        fail(channel, request, code, message, Map.of());
    }

    private void fail(ResponseChannel channel, E2ARequestContext request, String code, String message,
                      Map<String, Object> details) {
        channel.send(E2AResponse.error(request.requestId(), code, message, request.channel(), 0, false, details));
        channel.close();
    }

    /**
     * Run {@code history.get}. The handler streams the records and closes the channel itself; when it returns without
     *     closing, the answer is closed here so the transport never waits for a frame that will not come.
     *
     * @param channel the channel that carries the streamed records
     * @param request the request that asked for the history
     */
    private void history(ResponseChannel channel, E2ARequestContext request) {
        handler.history(request, channel);
        channel.close();
    }

    private void interrupt(E2ARequestContext request, ResponseChannel channel) {
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            fail(channel, request, E2AConstants.CODE_BAD_REQUEST, "session_id is required");
            return;
        }
        InFlightRegistry.Active active = registry.active(sessionId);
        if (active != null) {
            active.cancelled().set(true);
        }
        HandlerResult result = handler.interrupt(request);
        if (!result.isSuccess()) {
            if (active != null) {
                // The handler refused the interrupt, so the request keeps running as if nothing was asked.
                active.cancelled().set(false);
            }
            fail(channel, request, result.getCode(), result.getMessage(), result.getDetails());
            return;
        }
        registry.takePending(sessionId);
        Map<String, Object> payload = new LinkedHashMap<>(result.getResult());
        payload.putIfAbsent("accepted", true);
        payload.putIfAbsent("session_id", sessionId);
        payload.putIfAbsent("cancelled", active != null);
        channel.send(E2AResponse.complete(request.requestId(), payload, request.channel()));
        channel.close();
    }

    private void chat(E2ARequestContext request, ResponseChannel transport, String connectionId) {
        String sessionId = request.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            fail(transport, request, E2AConstants.CODE_BAD_REQUEST, "session_id is required");
            return;
        }
        InFlightRegistry.PendingApproval approval = registry.pending(sessionId);
        boolean isResume = approval != null && isApprovalAnswer(request);
        if (approval != null && !isResume) {
            fail(transport, request, E2AConstants.CODE_APPROVAL_PENDING,
                    "Answer or cancel the pending tool approval before starting another request");
            return;
        }
        OrderedStreamSender outbound = new OrderedStreamSender(senderExecutor);
        InFlightRegistry.Active active = new InFlightRegistry.Active(sessionId, request.requestId(), connectionId,
                new AtomicBoolean(), isResume, new AtomicInteger(-1), outbound);
        if (!registry.register(active)) {
            fail(transport, request, E2AConstants.CODE_SESSION_BUSY, "Session already has an active chat stream");
            return;
        }
        StreamChannel stream = new StreamChannel(active, transport);
        try {
            handler.chat(request, stream);
        } catch (RuntimeException error) {
            log.warn("chat failed, session_id={} request_id={}", sessionId, request.requestId(), error);
            if (!stream.isClosed()) {
                stream.send(E2AResponse.error(request.requestId(), E2AConstants.CODE_AGENT_EXECUTION_ERROR,
                        error.getMessage(), request.channel(), 0, true));
            } else {
                log.warn("chat failed after the answer was closed, the failure is not reported to the gateway");
            }
            stream.close();
        }
    }

    /**
     * True when a chat request carries the answer to a pending approval.
     *
     * @param request the request
     * @return whether the request is an approval answer
     */
    static boolean isApprovalAnswer(E2ARequestContext request) {
        Object answers = request.params().get("answers");
        if (!(answers instanceof List<?>)) {
            return false;
        }
        Object source = request.params().get("source");
        String sourceText = source == null ? "" : String.valueOf(source);
        return sourceText.isBlank() || sourceText.endsWith("_interrupt");
    }

    /**
     * True when a terminal frame is the approval request an execution paused on. The closing event of a stream
     * travels inside {@code body.result}, so the event type is read from there.
     *
     * @param response the frame
     * @return whether the frame asks the user a question
     */
    private static boolean isApprovalRequest(E2AResponse response) {
        Object result = response.body().get(E2AResponse.BODY_RESULT);
        return result instanceof Map<?, ?> event
                && E2AResponse.EVENT_ASK_USER_QUESTION.equals(event.get(E2AResponse.BODY_EVENT_TYPE));
    }

    /**
     * Channel of one chat request: numbers frames, keeps their order and releases the session when closed.
     *
     * <p>Frames are numbered in submission order and written through the request's own queue, so the closing
     * frame is always the last frame the gateway receives. The channel is the handler's view of the request:
     * it reports cancellation and refuses frames once closed.
     */
    private final class StreamChannel implements ResponseChannel {
        private final InFlightRegistry.Active active;
        private final ResponseChannel transport;
        private boolean isTerminated;

        StreamChannel(InFlightRegistry.Active active, ResponseChannel transport) {
            this.active = active;
            this.transport = transport;
        }

        @Override
        public synchronized void send(E2AResponse response) {
            if (isTerminated) {
                return;
            }
            if (response.isFinalFrame() && isApprovalRequest(response)) {
                registry.park(active.sessionId(), new InFlightRegistry.PendingApproval(active.requestId(),
                        List.of(), E2AResponse.EVENT_ASK_USER_QUESTION, response.body()));
            }
            int sequence = active.sequence().incrementAndGet();
            E2AResponse numbered = response.withSequence(sequence);
            active.outbound().execute(() -> transport.send(numbered));
        }

        @Override
        public synchronized void close() {
            if (isTerminated) {
                return;
            }
            isTerminated = true;
            if (active.isResume()) {
                registry.takePending(active.sessionId());
            }
            registry.release(active);
            active.outbound().execute(transport::close);
        }

        @Override
        public boolean isCancelled() {
            return active.cancelled().get();
        }

        /**
         * Returns whether the answer has been closed and no further frame will leave this channel.
         *
         * @return whether the answer has been closed and no further frame will leave this channel
         */
        synchronized boolean isClosed() {
            return isTerminated;
        }
    }

    /**
     * Cancel everything a connection held. Called when the transport connection closes.
     *
     * @param connectionId id of the closed connection
     */
    public void disconnect(String connectionId) {
        for (String sessionId : registry.sessionsOf(connectionId)) {
            InFlightRegistry.Active active = registry.active(sessionId);
            if (active != null) {
                active.cancelled().set(true);
            }
        }
    }

    /**
     * Cancel every in-flight request and clear the bookkeeping. Called on shutdown.
     */
    public void shutdown() {
        if (!isTerminated.compareAndSet(false, true)) {
            return;
        }
        for (InFlightRegistry.Active active : registry.all()) {
            active.cancelled().set(true);
        }
        registry.clear();
    }
}
