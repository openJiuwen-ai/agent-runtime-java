/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.transport;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.service.protocol.a2a.sdk.A2aAgent;
import com.openjiuwen.service.protocol.a2a.sdk.A2aTaskMapper;
import com.openjiuwen.service.protocol.a2a.spi.A2aMessageCustomizer;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AErrorResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AMethods;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.InvalidRequestError;
import org.a2aproject.sdk.spec.JSONParseError;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.PushNotificationNotSupportedError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JSON-RPC endpoint for the engine. Legacy A2A routes and SDK components are never imported.
 *
 * @since 0.1.6
 */
@RestController
public final class A2aEndpoint implements AutoCloseable {
    private static final String BASE = "${openjiuwen.service.engine.a2a.base-path:/engine/a2a}/{agentId}";
    private static final int MAX_REQUEST = 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Map<String, A2aAgent> agents;
    private final Set<String> advertised;
    private final String publicUrl;
    private final A2aMessageCustomizer customizer;
    private final Runnable cleanup;
    private final AtomicBoolean closed = new AtomicBoolean();

    public A2aEndpoint(Map<String, A2aAgent> agents, Set<String> advertised, String publicUrl,
            A2aMessageCustomizer customizer, Runnable cleanup) {
        this.agents = Map.copyOf(agents);
        this.advertised = Set.copyOf(advertised);
        this.publicUrl = publicUrl;
        this.customizer = customizer;
        this.cleanup = cleanup;
    }

    /**
     * Returns the discovery card for an advertised agent.
     *
     * @param agentId identifier of the addressed agent
     * @param request incoming HTTP request
     * @return serialized agent card and HTTP response metadata
     */
    @GetMapping(path = BASE + "/.well-known/agent-card.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> card(@PathVariable String agentId, HttpServletRequest request) {
        if (publicUrl == null || !advertised.contains(agentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            agents.get(agentId).check(subject(request), "discover");
        } catch (A2AError denied) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(json(A2aTaskMapper.card(agentId, publicUrl)));
    }

    /**
     * Dispatches an authenticated JSON-RPC request to the selected agent.
     *
     * @param agentId identifier of the addressed agent
     * @param request incoming HTTP request
     * @param response HTTP response to write
     * @return completion of the asynchronous JSON-RPC exchange
     */
    @PostMapping(path = BASE, consumes = MediaType.APPLICATION_JSON_VALUE)
    public DeferredResult<Void> rpc(@PathVariable String agentId, HttpServletRequest request,
            HttpServletResponse response) {
        TrustedSubject subject = subject(request);
        A2aAgent agent = agents.get(agentId);
        if (agent == null || closed.get()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return handle(agentId, agent, subject, request, response);
    }

    private DeferredResult<Void> handle(String agentId, A2aAgent agent, TrustedSubject subject,
            HttpServletRequest request, HttpServletResponse response) {
        DeferredResult<Void> done = new DeferredResult<>(Duration.ofMinutes(30).toMillis());
        Disposable.Swap connection = Disposables.swap();
        done.onCompletion(connection::dispose);
        done.onError(error -> connection.dispose());
        done.onTimeout(() -> {
            connection.dispose();
            if (!response.isCommitted()) {
                response.setStatus(504);
            }
            done.setResult(null);
        });
        Rpc call;
        try {
            call = parse(request);
        } catch (A2AError badRequest) {
            write(response, new A2AErrorResponse(badRequest), false);
            done.setResult(null);
            return done;
        }
        connection.update(Flux.defer(() -> dispatch(agentId, agent, subject, call))
                .subscribeOn(Schedulers.boundedElastic())
                .publishOn(Schedulers.boundedElastic(), 1)
                .doOnNext(value -> write(response, value, call.streaming()))
                .doOnError(error -> {
                    if (!(error instanceof UncheckedIOException)) {
                        String message = A2AMethods.GET_TASK_METHOD.equals(call.method())
                                ? "Task snapshot unconfirmed" : "Request unconfirmed. Read GetTask if available";
                        A2AError publicError = error instanceof A2AError known && !(error instanceof InternalError)
                                ? known : new InternalError(message);
                        write(response, new A2AErrorResponse(call.id(), publicError), response.isCommitted());
                    }
                }).subscribe(ignored -> { }, error -> done.setResult(null), () -> done.setResult(null)));
        return done;
    }

    private Flux<?> dispatch(String agentId, A2aAgent agent, TrustedSubject subject, Rpc call) {
        JsonNode params = call.params();
        if (!params.isObject() || params.findValue(A2aTaskMapper.RUNTIME) != null) {
            throw new InvalidParamsError();
        }
        // The 1.0 JSON-RPC client serializes absent protobuf strings as "". Only this exact
        // default denotes absence. An actual tenant must always come from the verified host.
        omitEmptyString(params, "tenant");
        if (params.has("tenant")) {
            throw new InvalidParamsError();
        }
        Object id = call.id();
        return switch (call.method()) {
            case A2AMethods.SEND_MESSAGE_METHOD -> agent.send(message(params), subject)
                    .map(task -> new SendMessageResponse(id, Task.class.cast(outbound(agentId, subject, task)))).flux();
            case A2AMethods.SEND_STREAMING_MESSAGE_METHOD -> agent.stream(message(params), subject)
                    .map(event -> new SendStreamingMessageResponse(id, outbound(agentId, subject, event)));
            case A2AMethods.GET_TASK_METHOD -> {
                Task task = agent.get(decode(params, TaskQueryParams.class), subject);
                yield Flux.just(new GetTaskResponse(id, Task.class.cast(outbound(agentId, subject, task))));
            }
            case A2AMethods.SUBSCRIBE_TO_TASK_METHOD -> agent.subscribe(decode(params, TaskIdParams.class), subject)
                    .map(event -> new SendStreamingMessageResponse(id, outbound(agentId, subject, event)));
            case A2AMethods.CANCEL_TASK_METHOD -> {
                CancelTaskParams cancel = decode(params, CancelTaskParams.class);
                agent.authorize(subject, cancel.id(), "cancel");
                // A Runtime receipt cannot establish a terminal cancellation. Do not invoke SDK cancel.
                throw new TaskNotCancelableError();
            }
            default -> throw new MethodNotFoundError();
        };
    }

    private StreamingEventKind outbound(String agentId, TrustedSubject subject, StreamingEventKind event) {
        if (customizer == null) {
            return event;
        }
        // SDK builders share nested metadata with the stored task and other subscribers.
        try {
            StreamingEventKind copy = JsonUtil.fromJson(JsonUtil.toJson(event), StreamingEventKind.class);
            return Objects.requireNonNull(customizer.onResponse(agentId, subject, copy));
        } catch (JsonProcessingException failure) {
            throw new InternalError("Unable to copy SDK response");
        }
    }

    private static void omitEmptyString(JsonNode parent, String name) {
        if (parent instanceof ObjectNode object && "".equals(parent.path(name).textValue())) {
            object.remove(name);
        }
    }

    private static MessageSendParams message(JsonNode params) {
        JsonNode message = params.path("message");
        JsonNode config = params.path("configuration");
        if (config.hasNonNull("taskPushNotificationConfig") || config.hasNonNull("pushNotificationConfig")) {
            throw new PushNotificationNotSupportedError();
        }
        if (params.has("metadata") && (!params.path("metadata").isObject() || !params.path("metadata").isEmpty())) {
            throw new InvalidParamsError();
        }
        if (message.has("metadata") && !message.path("metadata").isObject()
                || params.has("configuration") && !config.isObject()) {
            throw new InvalidParamsError();
        }
        if (!message.path("messageId").isTextual() || !message.path("parts").isArray()
                || message.path("parts").isEmpty()) {
            throw new InvalidParamsError();
        }
        if (message.has("taskId") && !message.get("taskId").isTextual()
                || message.has("contextId") && !message.get("contextId").isTextual()) {
            throw new InvalidParamsError();
        }
        omitEmptyString(message, "contextId");
        omitEmptyString(message, "taskId");
        for (JsonNode part : message.get("parts")) {
            omitEmptyString(part, "filename");
            omitEmptyString(part, "mediaType");
            if (part instanceof ObjectNode object && part.path("metadata").isObject() && part.path("metadata")
                    .isEmpty()) {
                object.remove("metadata");
            }
            if (!part.path("text").isTextual() || part.size() != 1) {
                throw new UnsupportedOperationError();
            }
        }
        return decode(params, MessageSendParams.class);
    }

    private static <T> T decode(JsonNode params, Class<T> type) {
        if (type != MessageSendParams.class && (!params.path("id").isTextual()
                || params.path("id").textValue().isBlank())) {
            throw new InvalidParamsError();
        }
        try {
            return JsonUtil.fromJson(params.toString(), type);
        } catch (JsonProcessingException | RuntimeException invalid) {
            throw new InvalidParamsError();
        }
    }

    private static Rpc parse(HttpServletRequest request) {
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_REQUEST + 1);
            if (body.length > MAX_REQUEST) {
                throw new InvalidRequestError();
            }
            JsonNode root = JSON.readTree(body);
            JsonNode id = root.path("id");
            if (!"2.0".equals(root.path("jsonrpc").textValue()) || !root.path("method").isTextual()
                    || !id.isTextual() && !(id.isIntegralNumber() && id.canConvertToLong())) {
                throw new InvalidRequestError();
            }
            return new Rpc(id.isTextual() ? id.textValue() : id.longValue(), root.get("method").textValue(),
                    root.path("params"));
        } catch (IOException invalid) {
            throw new JSONParseError();
        }
    }

    private static TrustedSubject subject(HttpServletRequest request) {
        return EntryAccess.subject(request.getAttribute(EntryAccess.SUBJECT), request.getUserPrincipal())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    private static void write(HttpServletResponse response, Object value, boolean isStreaming) {
        String body = json(value);
        try {
            if (!response.isCommitted()) {
                response.setContentType(isStreaming ? MediaType.TEXT_EVENT_STREAM_VALUE
                        : MediaType.APPLICATION_JSON_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setHeader("Cache-Control", "no-store");
            }
            String wire = isStreaming ? "data: " + body + "\n\n" : body;
            response.getOutputStream().write(wire.getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
        } catch (IOException disconnected) {
            throw new UncheckedIOException(disconnected);
        }
    }

    private static String json(Object response) {
        try {
            String encoded = JsonUtil.toJson(response);
            // The SDK wraps a StreamingEventKind as {task: ...}; GetTask returns the task directly.
            if (response instanceof GetTaskResponse) {
                if (!(JSON.readTree(encoded) instanceof ObjectNode rpc)) {
                    throw new InternalError("Expected an SDK response object");
                }
                if (rpc.path("result").has("task")) {
                    rpc.set("result", rpc.path("result").get("task"));
                }
                return rpc.toString();
            }
            return encoded;
        } catch (JsonProcessingException | IOException failure) {
            throw new InternalError("Unable to encode SDK response");
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cleanup.run();
        }
    }

    private record Rpc(Object id, String method, JsonNode params) {
        boolean streaming() {
            return A2AMethods.SEND_STREAMING_MESSAGE_METHOD.equals(method)
                    || A2AMethods.SUBSCRIBE_TO_TASK_METHOD.equals(method);
        }
    }
}
