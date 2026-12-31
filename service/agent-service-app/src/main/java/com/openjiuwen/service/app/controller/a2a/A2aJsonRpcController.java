/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.openjiuwen.service.adapters.common.concurrent.VirtualThreadSupport;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.hosting.HostedAgentRuntime;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.paths.A2AServicePaths;
import com.openjiuwen.service.spec.security.AuthorizedResource;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.A2AMethods;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JSON-RPC controller for A2A protocol endpoints. Handles {@code SendMessage}, {@code SendStreamingMessage},
 * {@code GetTask}, and {@code SubscribeToTask} methods.
 *
 * @since 0.1.0
 */
@RestController
@ConditionalOnProperty(name = "openjiuwen.service.ingress", havingValue = "legacy-a2a", matchIfMissing = true)
public class A2aJsonRpcController {
    private static final Logger log = LoggerFactory.getLogger(A2aJsonRpcController.class);

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * Executor that drives A2A SSE subscription. On JDK 21 each subscription runs on its own
     * virtual thread; on JDK 17 a small daemon platform pool is used. This keeps the A2A
     * streaming path off {@code ForkJoinPool.commonPool()} so that long-lived subscriptions
     * do not starve the common pool and benefit from virtual-thread scaling.
     */
    private static final Executor SSE_EXECUTOR = createSseExecutor();

    private final RequestHandler requestHandler;

    private ObjectProvider<TaskAdmissionGate> admissionGateProvider;

    private ObjectProvider<TaskAdmissionService> admissionServiceProvider;

    private A2AProperties a2aProperties;

    private ObjectProvider<A2AIngressHook> ingressHookProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostedIngressResolver hostedResolver;

    /**
     * Constructs the JSON-RPC controller.
     *
     * @param requestHandler the A2A SDK request handler
     */
    public A2aJsonRpcController(RequestHandler requestHandler) {
        this.requestHandler = requestHandler;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setAdmissionGateProvider(ObjectProvider<TaskAdmissionGate> admissionGateProvider) {
        this.admissionGateProvider = admissionGateProvider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAdmissionServiceProvider(ObjectProvider<TaskAdmissionService> admissionServiceProvider) {
        this.admissionServiceProvider = admissionServiceProvider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setA2aProperties(A2AProperties a2aProperties) {
        this.a2aProperties = a2aProperties;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIngressHookProvider(ObjectProvider<A2AIngressHook> provider) {
        ingressHookProvider = provider;
    }

    /**
     * Handles all A2A JSON-RPC requests via {@code POST} on the standard and no-slash paths.
     *
     * @param rawBody the raw JSON-RPC request body
     * @param servletRequest the HTTP servlet request
     * @return the JSON-RPC response entity
     */
    @PostMapping({A2AServicePaths.A2A_JSONRPC, A2AServicePaths.A2A_JSONRPC_NO_SLASH, A2AServicePaths.HOSTED_AGENT_RPC})
    @AuthorizedResource(resource = "a2a", action = "rpc")
    public ResponseEntity<?> handleJsonRpc(@RequestBody(required = false) String rawBody,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        // Content-Length pre-check: reject oversized or
        // chunked bodies with HTTP 413 before JSON-RPC parsing; -1 disables the check.
        long maxMessageBytes = a2aProperties != null
                ? a2aProperties.getMaxMessageBytes()
                : com.openjiuwen.service.spec.part.A2aPartLimits.DEFAULT_MAX_REQUEST_BODY_BYTES;
        long contentLength = servletRequest.getContentLengthLong();
        if (maxMessageBytes >= 0 && (contentLength < 0 || contentLength > maxMessageBytes)) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        A2aJsonRpcProtocol.Request request;
        try {
            request = A2aJsonRpcProtocol.parseRequest(rawBody);
        } catch (A2aJsonRpcProtocol.RequestException e) {
            return A2aJsonRpcProtocol.errorResponse(e.getRequestId(), e.getError());
        }
        String method = request.method();
        Object id = request.id();
        ServerCallContext ctx = buildCallContext(servletRequest);
        try {
            return dispatch(method, request, id, ctx, servletRequest);
        } catch (HostedIngressResolver.SelectionException error) {
            if (error.status() == 503 || hostedResolver == null) {
                return ResponseEntity.status(error.status()).body(Map.of("type", "error", "error", error.getMessage()));
            }
            return A2aJsonRpcProtocol.errorResponse(id, new InvalidParamsError(error.getMessage()));
        } catch (A2AError e) {
            releasePreAcquiredAdmission(ctx);
            log.info("A2A protocol error: method={}, code={}, message={}", method, e.getCode(), e.getMessage());
            return A2aJsonRpcProtocol.errorResponse(id, e);
        } catch (RuntimeException | org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException e) {
            releasePreAcquiredAdmission(ctx);
            log.error("A2A request failed", e);
            return A2aJsonRpcProtocol.errorResponse(id, new InternalError("Internal error"));
        }
    }

    /**
     * Routes one parsed JSON-RPC request to its handler method.
     *
     * @param method the JSON-RPC method name
     * @param request the parsed JSON-RPC request
     * @param id the JSON-RPC request id
     * @param ctx the server call context
     * @param servletRequest HTTP request carrying the route selection
     * @return the JSON-RPC response entity
     * @throws org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException when the
     *         response payload cannot be serialized
     */
    private ResponseEntity<?> dispatch(String method, A2aJsonRpcProtocol.Request request, Object id,
            ServerCallContext ctx, jakarta.servlet.http.HttpServletRequest servletRequest)
            throws org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException {
        return switch (method) {
            case A2AMethods.SEND_MESSAGE_METHOD -> {
                ctx.getState().put("_a2a_stream", false);
                var params = A2aJsonRpcParamsParser.parseMessageSendParams(request.payload());
                validateInlinePushNotificationConfig(params);
                Optional<HostedAgentRuntime> target = selectTarget(servletRequest, request.payload());
                target.ifPresent(runtime -> validateHostedTask(runtime, params.message()));
                Optional<Task> receipt = ingressReceipt(params, ctx, target);
                if (receipt.isPresent()) {
                    yield ResponseEntity.ok(serializeA2aJson(new SendMessageResponse(id, receipt.get())));
                }
                Optional<String> admissionRejection = admissionRejectionCode(ctx, params.message().contextId());
                if (admissionRejection.isPresent()) {
                    yield admissionRejectedResponse(id, admissionRejection.get());
                }
                EventKind result = selectedHandler(target).onMessageSend(params, ctx);
                yield ResponseEntity.ok(serializeA2aJson(new SendMessageResponse(id, result)));
            }
            case A2AMethods.SEND_STREAMING_MESSAGE_METHOD -> {
                ctx.getState().put("_a2a_stream", true);
                var params = A2aJsonRpcParamsParser.parseMessageSendParams(request.payload());
                validateInlinePushNotificationConfig(params);
                Optional<HostedAgentRuntime> target = selectTarget(servletRequest, request.payload());
                target.ifPresent(runtime -> validateHostedTask(runtime, params.message()));
                Optional<Task> receipt = ingressReceipt(params, ctx, target);
                if (receipt.isPresent()) {
                    yield streamToSse(A2AIngressHook.receiptPublisher(receipt.get()), id);
                }
                Optional<String> admissionRejection = admissionRejectionCode(ctx, params.message().contextId());
                if (admissionRejection.isPresent()) {
                    yield admissionRejectedResponse(id, admissionRejection.get());
                }
                Flow.Publisher<StreamingEventKind> pub = selectedHandler(target).onMessageSendStream(params, ctx);
                yield streamToSse(pub, id);
            }
            case A2AMethods.GET_TASK_METHOD -> handleGetTask(request.payload(), id, ctx, servletRequest);
            case A2AMethods.SUBSCRIBE_TO_TASK_METHOD ->
                handleSubscribeToTask(request.payload(), id, ctx, servletRequest);
            default -> A2aJsonRpcProtocol.errorResponse(id,
                    new MethodNotFoundError(null, "Method not found: " + method, null));
        };
    }

    private Optional<Task> ingressReceipt(org.a2aproject.sdk.spec.MessageSendParams params, ServerCallContext context,
            Optional<HostedAgentRuntime> target) {
        A2AIngressHook hook = target.isPresent()
                ? target.get().extension(A2AIngressHook.class).orElse(null)
                : ingressHookProvider == null ? null : ingressHookProvider.getIfUnique();
        if (hook == null) {
            return Optional.empty();
        }
        Optional<Task> receipt = hook.handle(params, context, target.map(HostedAgentRuntime::agentId).orElse(null));
        receipt.ifPresent(task -> A2AIngressHook.validateReceipt(params, task));
        return receipt;
    }

    /**
     * Authoritative admission at the transport entry. When a bounded gate is
     * configured, runs the unified two-level classification first — the
     * event-safety stall check before acquiring, then the pool-exhaustion
     * attribution when the quota is full — and on success acquires a permit
     * synchronously and marks the call context so {@code A2AAgentExecutor}
     * adopts the already-held permit instead of acquiring a second one; the
     * permit is returned when the round's consequence lands. This closes the
     * race window of the former read-only pre-check, in which a request that
     * slipped through was rejected inside the SDK pipeline and surfaced as an
     * asynchronous A2AError (HTTP 500 on the streaming path) instead of a
     * clean synchronous 503.
     *
     * @param ctx the server call context that carries the handover marker
     * @param conversationId the conversation identifier for rejection logging
     * @return the rejection businessCode when the request must be rejected
     *         with HTTP 503; empty when the request is admitted
     */
    private Optional<String> admissionRejectionCode(ServerCallContext ctx, String conversationId) {
        Optional<TaskAdmissionGate> admissionGate = admissionGate();
        if (admissionGate.isEmpty() || admissionGate.get().limit() < 0) {
            return Optional.empty();
        }
        Optional<String> eventRejection = admissionService().map(TaskAdmissionService::checkEventSafety)
                .orElse(Optional.empty());
        if (eventRejection.isPresent()) {
            logRejected(conversationId, eventRejection.get());
            return eventRejection;
        }
        TaskAdmissionGate gate = admissionGate.get();
        if (gate.tryAcquire()) {
            ctx.getState().put(A2AAgentExecutor.PRE_ACQUIRED_ADMISSION_KEY, Boolean.TRUE);
            return Optional.empty();
        }
        String businessCode = admissionService().map(TaskAdmissionService::classifyPoolExhaustion)
                .orElse(TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED);
        logRejected(conversationId, businessCode);
        return Optional.of(businessCode);
    }

    /**
     * Resolves the admission service (the release coordinator's
     * classification surface), when configured.
     *
     * @return the service wrapped as {@link Optional}; empty when no
     *         {@code TaskAdmissionService} bean is available — classification
     *         then degrades to the plain concurrency-limit code
     */
    private Optional<TaskAdmissionService> admissionService() {
        if (admissionServiceProvider == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(admissionServiceProvider.getIfAvailable());
    }

    /**
     * Returns the pre-acquired permit when the request failed synchronously
     * before the agent executor adopted it (e.g. parameter validation inside
     * the SDK). The state-map removal is atomic, so the compensating release
     * runs exactly once: on the normal path the executor adopted the marker,
     * the round lease owns the release lifecycle (coordinator releases on
     * consequence landing or TTL) and this method is a no-op.
     *
     * @param ctx the server call context carrying the handover marker
     */
    private void releasePreAcquiredAdmission(ServerCallContext ctx) {
        if (ctx.getState().remove(A2AAgentExecutor.PRE_ACQUIRED_ADMISSION_KEY) == null) {
            return;
        }
        admissionGate().ifPresent(admissionGate -> {
            admissionGate.release();
            // The executor never adopted the permit (sync failure before agent
            // submission), so this release is not paired with task_released —
            // log it to keep gate-count changes traceable.
            log.warn("[CONCURRENCY] admission_returned reason=\"sync_failure_before_execution\" "
                    + "currentActive={} maxConcurrent={}", admissionGate.currentCount(), admissionGate.limit());
        });
    }

    /**
     * Resolves the admission gate bean, when configured.
     *
     * @return the gate wrapped as {@link Optional}; empty when no
     *         {@code TaskAdmissionGate} bean is available
     */
    private Optional<TaskAdmissionGate> admissionGate() {
        if (admissionGateProvider == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(admissionGateProvider.getIfAvailable());
    }

    private void logRejected(String conversationId, String businessCode) {
        admissionGate().ifPresent(gate -> log.warn(
                "[CONCURRENCY] task_rejected conversationId={} " + "currentActive={} maxConcurrent={} businessCode={}",
                conversationId, gate.currentCount(), gate.limit(), businessCode));
    }

    private static ResponseEntity<String> admissionRejectedResponse(Object id, String businessCode) {
        return A2aJsonRpcProtocol.errorResponse(id, new A2AError(A2AErrorCodes.INTERNAL.code(),
                A2AAgentExecutor.ADMISSION_REJECTED_MESSAGE, Map.of("businessCode", businessCode)),
                HttpStatus.SERVICE_UNAVAILABLE);
    }

    private ResponseEntity<SseEmitter> streamToSse(Flow.Publisher<StreamingEventKind> publisher, Object requestId) {
        SseEmitter emitter = new SseEmitter(0L);
        SseSubscriber subscriber = new SseSubscriber(emitter, requestId);
        emitter.onCompletion(subscriber::cancel);
        emitter.onError(error -> subscriber.cancel());
        emitter.onTimeout(() -> {
            subscriber.cancel();
            emitter.complete();
        });
        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> publisher.subscribe(subscriber), SSE_EXECUTOR);
        task.whenComplete((ignored, failure) -> {
            if (failure != null) {
                log.error("A2A SSE subscription failed requestId={}", requestId, failure);
                // subscribe() may throw synchronously (e.g. executor rejection) before the
                // subscriber's onError is wired; without this the emitter never completes
                // and the SSE connection hangs until the client times out. Complete on an
                // already-completed emitter is a no-op, so this is safe on all paths.
                subscriber.cancel();
                emitter.completeWithError(failure);
            }
        });
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
    }

    private static final class SseSubscriber implements Flow.Subscriber<StreamingEventKind> {
        private final SseEmitter emitter;
        private final Object requestId;
        private final AtomicBoolean disconnected = new AtomicBoolean();
        private final AtomicReference<Flow.Subscription> active = new AtomicReference<>();

        private SseSubscriber(SseEmitter emitter, Object requestId) {
            this.emitter = emitter;
            this.requestId = requestId;
        }

        private void cancel() {
            disconnected.set(true);
            Flow.Subscription subscription = active.getAndSet(null);
            if (subscription != null) {
                subscription.cancel();
            }
        }

        /**
         * Called when the subscription is established.
         *
         * @param s the flow subscription
         */
        @Override
        public void onSubscribe(Flow.Subscription s) {
            active.set(s);
            // The servlet can finish before the asynchronous subscribe call returns.
            if (disconnected.get()) {
                cancel();
                return;
            }
            s.request(1);
        }

        /**
         * Called when a new streaming event is received.
         *
         * @param e the streaming event
         */
        @Override
        public void onNext(StreamingEventKind e) {
            try {
                String data = A2aJsonRpcProtocol.resultEnvelope(requestId, serializeA2aJson(e));
                emitter.send(SseEmitter.event().name("jsonrpc").data(data));
                Flow.Subscription subscription = active.get();
                if (subscription != null) {
                    subscription.request(1);
                }
            } catch (org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException | java.io.IOException
                    | RuntimeException ex) {
                log.error("A2A SSE event delivery failed requestId={}", requestId, ex);
                cancel();
                emitter.completeWithError(ex);
            }
        }

        /**
         * Called when the stream encounters an error.
         *
         * @param t the error
         */
        @Override
        public void onError(Throwable t) {
            log.error("A2A SSE publisher failed requestId={}", requestId, t);
            active.set(null);
            emitter.completeWithError(t);
        }

        /**
         * Called when the stream completes normally.
         */
        @Override
        public void onComplete() {
            active.set(null);
            emitter.complete();
        }
    }

    private ResponseEntity<?> handleGetTask(JsonObject request, Object id, ServerCallContext ctx,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        TaskQueryParams tqp = A2aJsonRpcParamsParser.parseTaskQueryParams(request);
        Task task = selectedHandler(selectTarget(servletRequest, request)).onGetTask(tqp, ctx);
        return jsonRpcResponse(id, task);
    }

    private ResponseEntity<SseEmitter> handleSubscribeToTask(JsonObject request, Object id, ServerCallContext ctx,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        TaskIdParams params = A2aJsonRpcParamsParser.parseTaskIdParams(request);
        Flow.Publisher<StreamingEventKind> publisher = selectedHandler(selectTarget(servletRequest, request))
                .onSubscribeToTask(params, ctx);
        return streamToSse(publisher, id);
    }

    private Optional<HostedAgentRuntime> selectTarget(jakarta.servlet.http.HttpServletRequest request,
            JsonObject payload) {
        Object variables = request
                .getAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        Object routeId = variables instanceof Map<?, ?> paths ? paths.get("agentId") : null;
        if (routeId != null && !(routeId instanceof String)) {
            throw new IllegalStateException("Agent route variable must be a string");
        }
        String agentId = routeId instanceof String id ? id : null;
        if (hostedResolver == null) {
            if (agentId != null) {
                throw new HostedIngressResolver.SelectionException(404, "NOT_FOUND", "Not found");
            }
            return Optional.empty();
        }
        JsonElement tenant = payload.getAsJsonObject("params").get("tenant");
        if (tenant != null && !tenant.isJsonNull() && (!tenant.isJsonPrimitive()
                || !tenant.getAsJsonPrimitive().isString() || !tenant.getAsString().isEmpty())) {
            throw new InvalidParamsError("Hosted runtime does not support tenant selection");
        }
        HostedAgentRuntime target = hostedResolver.resolveOrDefault(agentId);
        HostedIngressResolver.selected(request, target);
        return Optional.of(target);
    }

    private RequestHandler selectedHandler(Optional<HostedAgentRuntime> target) {
        return target.map(HostedAgentRuntime::requestHandler).orElse(requestHandler);
    }

    private static void validateHostedTask(HostedAgentRuntime target, org.a2aproject.sdk.spec.Message message) {
        if (message.taskId() == null || message.taskId().isEmpty()) {
            return;
        }
        Task task = target.taskStore().get(message.taskId());
        if (task == null) {
            throw new TaskNotFoundError();
        }
        if (message.contextId() != null && !message.contextId().equals(task.contextId())) {
            throw new InvalidParamsError("Task context does not match message context");
        }
    }

    private void validateInlinePushNotificationConfig(org.a2aproject.sdk.spec.MessageSendParams params) {
        if (params == null || params.configuration() == null
                || params.configuration().taskPushNotificationConfig() == null) {
            return;
        }
        A2aPushNotificationCallbackUrlPolicy.validateCallbackUrl(params.configuration().taskPushNotificationConfig(),
                a2aProperties == null ? java.util.List.of() : a2aProperties.getCallbackAllowedHosts());
    }

    /**
     * Builds a JSON-RPC success response, unwrapping the streaming event discriminator that {@link JsonUtil#toJson}
     * adds for {@link StreamingEventKind} / {@link EventKind} types.
     *
     * @param id the JSON-RPC request ID
     * @param result the result object to serialize
     * @return the JSON-RPC success response entity
     */
    private static ResponseEntity<String> jsonRpcResponse(Object id, Object result) {
        try {
            JsonElement resultElement = JsonParser.parseString(JsonUtil.toJson(result));
            // StreamingEventKindTypeAdapter wraps as {"task":{...}} — unwrap it
            JsonObject obj = resultElement.getAsJsonObject();
            if (obj.size() == 1) {
                String key = obj.keySet().iterator().next();
                if ("task".equals(key) || "message".equals(key) || "statusUpdate".equals(key)
                        || "artifactUpdate".equals(key)) {
                    resultElement = obj.get(key);
                }
            }
            return ResponseEntity.ok(A2aJsonRpcProtocol.resultEnvelope(id, resultElement));
        } catch (RuntimeException | org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException e) {
            log.error("Failed to serialize JSON-RPC response", e);
            return A2aJsonRpcProtocol.errorResponse(id, new InternalError("Internal error"));
        }
    }

    static String serializeA2aJson(Object value) throws org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException {
        return GSON.toJson(JsonParser.parseString(JsonUtil.toJson(value)));
    }

    private ServerCallContext buildCallContext(jakarta.servlet.http.HttpServletRequest req) {
        var ctx = new ServerCallContext(UnauthenticatedUser.INSTANCE,
                Map.of("remote-addr", req.getRemoteAddr(), "path", req.getRequestURI()), Set.of());
        ctx.getState().put(ServerCallContext.STRICT_CONTEXT_VALIDATION_KEY, false);
        Map<String, String> ingressHeaders = A2AMessageContext.tenantHeadersFrom(req);
        if (!ingressHeaders.isEmpty()) {
            ctx.getState().put(A2AMessageContext.INGRESS_HEADERS_STATE_KEY, ingressHeaders);
        }
        return ctx;
    }

    /**
     * Builds the SSE subscription executor. On JDK 21+ uses a per-task virtual-thread executor so each
     * A2A streaming subscription runs on its own virtual thread; on JDK 17 falls back to a small
     * daemon platform-thread pool sized to the CPU count. The platform pool is unbounded-queue
     * cached-style: subscriptions are long-lived but few, and a cached pool avoids rejecting under
     * bursty load while still bounding peak threads by the subscription count.
     *
     * @return executor for driving {@code publisher.subscribe(...)}
     */
    private static Executor createSseExecutor() {
        if (VirtualThreadSupport.isSupported()) {
            return VirtualThreadSupport.newVirtualExecutor("a2a-sse",
                    (thread, error) -> log.error("Uncaught A2A SSE thread={}", thread.getName(), error));
        }
        AtomicInteger idx = new AtomicInteger();
        return new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "a2a-sse-" + idx.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler(
                            (source, error) -> log.error("Uncaught A2A SSE thread={}", source.getName(), error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }
}
