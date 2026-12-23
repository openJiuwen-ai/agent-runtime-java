/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryRequest;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizedResource;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeInputBoundaryFactory;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MVC stack Query controller ({@code POST /v1/query} and legacy
 * {@code POST /query}).
 *
 * @since 2026-07-03
 */
@RestController
@ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class QueryMvcController {
    private static final Logger log = LoggerFactory.getLogger(QueryMvcController.class);

    private final ObjectProvider<ServeOrchestrator> orchestratorProvider;

    private final ObjectProvider<AgentReadiness> readinessProvider;

    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostedIngressResolver hostedResolver;

    private final ObjectProvider<ServeInputBoundaryFactory> inputBoundaryProvider;

    /**
     * Creates the MVC controller with its standard query dependencies.
     *
     * @param orchestratorProvider query orchestrator provider
     * @param readinessProvider agent readiness provider
     * @param objectMapper JSON mapper
     */
    public QueryMvcController(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, ObjectMapper objectMapper) {
        this(orchestratorProvider, readinessProvider, objectMapper, null);
    }

    /**
     * Creates the MVC controller with the optional input boundary extension.
     *
     * @param orchestratorProvider query orchestrator provider
     * @param readinessProvider agent readiness provider
     * @param objectMapper JSON mapper
     * @param inputBoundaryProvider optional input boundary provider
     */
    @Autowired
    public QueryMvcController(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, ObjectMapper objectMapper,
            ObjectProvider<ServeInputBoundaryFactory> inputBoundaryProvider) {
        this.orchestratorProvider = orchestratorProvider;
        this.readinessProvider = readinessProvider;
        this.objectMapper = objectMapper;
        this.inputBoundaryProvider = inputBoundaryProvider;
    }

    /**
     * Handles {@code POST /v1/query} requests.
     *
     * @param rawBody the raw request body
     * @param headers the HTTP headers
     * @param servletRequest the servlet request
     * @param response the servlet response
     * @return an SSE emitter for streaming, or null for sync responses
     * @throws IOException on write errors
     */
    @PostMapping(AgentServicePaths.QUERY_V1)
    @AuthorizedResource(resource = "query", action = "execute", resourceIdProperty = "conversationId")
    public SseEmitter queryV1(@RequestBody String rawBody, @RequestHeader HttpHeaders headers,
            jakarta.servlet.http.HttpServletRequest servletRequest, jakarta.servlet.http.HttpServletResponse response)
            throws IOException {
        return handleQuery(rawBody, headers, servletRequest, response);
    }

    /**
     * Validates and dispatches a query request for both v1 and legacy paths.
     *
     * @param rawBody raw JSON request body
     * @param headers inbound HTTP headers
     * @param servletRequest servlet request
     * @param response servlet response
     * @return SSE emitter when streaming succeeds, otherwise {@code null}
     * @throws IOException when writing error or sync JSON responses fails
     */
    SseEmitter handleQuery(String rawBody, HttpHeaders headers, jakarta.servlet.http.HttpServletRequest servletRequest,
            jakarta.servlet.http.HttpServletResponse response) throws IOException {
        QueryRequest request;
        try {
            request = parseQueryRequest(rawBody, servletRequest);
        } catch (com.fasterxml.jackson.databind.JsonMappingException failure) {
            writeJson(response, HttpStatus.BAD_REQUEST.value(), Map.of("type", "error", "error",
                    "request body must be a JSON object"));
            return null;
        }
        QueryIngressSupport.ValidationResult validation = QueryIngressSupport.validateAndBuild(request, headers);
        if (!validation.isValid()) {
            writeJson(response, validation.errorStatus(), validation.errorBody());
            return null;
        }
        validateAndBuildMetadata(validation.serveRequest(), headers, servletRequest, rawBody);
        servletRequest.setAttribute(QueryIngressSupport.CONVERSATION_ID_ATTRIBUTE,
                validation.serveRequest().getConversationId());
        if (!isAgentReady()) {
            writeJson(response, HttpStatus.SERVICE_UNAVAILABLE.value(), QueryIngressSupport.agentNotReady());
            return null;
        }
        ServeOrchestrator orchestrator;
        try {
            if (hostedResolver == null) {
                orchestrator = orchestratorProvider.getIfAvailable();
            } else {
                var target = hostedResolver.resolveOrDefault(request.getAgentId());
                HostedIngressResolver.selected(servletRequest, target);
                orchestrator = target.orchestrator();
            }
        } catch (HostedIngressResolver.SelectionException error) {
            writeJson(response, error.status(), Map.of("type", "error", "error", error.getMessage(),
                    "reason", error.reason()));
            return null;
        }
        if (orchestrator == null) {
            writeJson(response, HttpStatus.SERVICE_UNAVAILABLE.value(), QueryIngressSupport.serviceUnavailable());
            return null;
        }
        if (inputBoundaryProvider != null) {
            validation.serveRequest().setInputTurnContext(inputBoundaryProvider.getIfAvailable());
        }
        if (request.isStream()) {
            return streamResponse(orchestrator, validation.serveRequest(), response);
        }
        QueryResponse queryResponse = orchestrator.query(validation.serveRequest());
        writeJson(response, HttpStatus.OK.value(), queryResponse);
        return null;
    }

    private QueryRequest parseQueryRequest(String rawBody, jakarta.servlet.http.HttpServletRequest request)
            throws IOException {
        try {
            return objectMapper.readValue(rawBody, QueryRequest.class);
        } catch (com.fasterxml.jackson.databind.JsonMappingException failure) {
            boolean isStrictRequestField = failure.getPath().stream()
                    .anyMatch(reference -> "agent_id".equals(reference.getFieldName())
                            || "model_name".equals(reference.getFieldName()));
            if (isStrictRequestField) {
                throw new org.springframework.http.converter.HttpMessageNotReadableException(
                        "Invalid agent_id or model_name", failure,
                        new org.springframework.http.server.ServletServerHttpRequest(request));
            }
            throw failure;
        }
    }

    private SseEmitter streamResponse(ServeOrchestrator orchestrator,
            com.openjiuwen.service.spec.dto.ServeRequest serveRequest,
            jakarta.servlet.http.HttpServletResponse response) throws IOException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
        response.setHeader(HttpHeaders.CONNECTION, "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> {
            cancelled.set(true);
            emitter.complete();
        });
        emitter.onError(error -> cancelled.set(true));
        try {
            QuerySsePumpExecutor.execute(() -> streamToEmitter(orchestrator, serveRequest, emitter, cancelled));
        } catch (RejectedExecutionException ex) {
            log.warn("SSE pump pool saturated for conversation_id={}", serveRequest.getConversationId());
            writeJson(response, HttpStatus.SERVICE_UNAVAILABLE.value(), QueryIngressSupport.streamPumpSaturated());
            return null;
        }
        return emitter;
    }

    private void streamToEmitter(ServeOrchestrator orchestrator,
            ServeRequest serveRequest, SseEmitter emitter, AtomicBoolean cancelled) {
        QueryStreamObserver observer = createStreamObserver(emitter, cancelled, serveRequest.getConversationId());
        try {
            orchestrator.streamQuery(serveRequest, observer);
        } catch (CancellationException ex) {
            observer.onComplete();
        } catch (RuntimeException ex) {
            observer.onError(ex);
        }
    }

    private QueryStreamObserver createStreamObserver(SseEmitter emitter, AtomicBoolean cancelled,
            String conversationId) {
        AtomicBoolean errorEventSent = new AtomicBoolean(false);
        AtomicBoolean terminated = new AtomicBoolean(false);
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (isCancelled() || terminated.get()) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event().data(QuerySseSupport.toSseData(chunk, objectMapper)));
                    if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
                        errorEventSent.set(true);
                    }
                } catch (IOException | RuntimeException ex) {
                    cancelled.set(true);
                    throw new CancellationException(ex.getMessage());
                }
            }

            @Override
            public void onError(Throwable error) {
                if (isCancelled() || !terminated.compareAndSet(false, true)) {
                    return;
                }
                log.error("Stream query failed for conversation_id={}", conversationId, error);
                if (!errorEventSent.get()) {
                    sendTerminalError(emitter, conversationId, cancelled, error);
                }
                emitter.complete();
            }

            @Override
            public void onComplete() {
                if (!isCancelled() && terminated.compareAndSet(false, true)) {
                    emitter.complete();
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };
    }

    private void sendTerminalError(SseEmitter emitter, String conversationId, AtomicBoolean cancelled,
            Throwable failure) {
        Map<String, Object> payload = QueryIngressSupport.agentExecutionFailed(conversationId);
        if (failure instanceof AgentExecutionException executionFailure) {
            var descriptor = executionFailure.getDescriptor();
            payload.put("code", descriptor.code());
            payload.put("retryable", descriptor.isRetryable());
        }
        QueryChunk chunk = new QueryChunk(QueryChunk.TYPE_ERROR, payload);
        try {
            emitter.send(SseEmitter.event().data(QuerySseSupport.toSseData(chunk, objectMapper)));
        } catch (IOException | IllegalStateException ex) {
            cancelled.set(true);
            log.warn("Failed to send terminal SSE error for conversation_id={}", conversationId, ex);
        }
    }

    private boolean isAgentReady() {
        AgentReadiness readiness = readinessProvider.getIfAvailable();
        return readiness == null || readiness.isAgentLoaded();
    }

    private void writeJson(jakarta.servlet.http.HttpServletResponse response, int status, Object value)
            throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), value);
    }

    /**
     * Builds request metadata from headers, query parameters, path, and parsed body.
     *
     * @param sr serve request to enrich
     * @param headers inbound HTTP headers
     * @param servletRequest servlet request for path and query params
     * @param rawBody raw JSON request body
     */
    void validateAndBuildMetadata(ServeRequest sr, HttpHeaders headers,
            jakarta.servlet.http.HttpServletRequest servletRequest, String rawBody) {
        Map<String, String> queryMap = new LinkedHashMap<>();
        servletRequest.getParameterMap().forEach((k, v) -> queryMap.put(k, v[0]));
        Map<String, Object> bodyMap;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(rawBody, Map.class);
            bodyMap = parsed;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // fallback to raw body on parse error
            bodyMap = Map.of("_parse_error", "body_size=" + rawBody.length());
        }
        sr.setMetadata(QueryIngressSupport.buildMetadata(headers, queryMap, servletRequest.getRequestURI(), bodyMap));
    }
}

@RestController
@ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = QueryIngressSupport.LEGACY_PATH_PROPERTY, havingValue = "true", matchIfMissing = true)
class QueryLegacyMvcController {
    private final QueryMvcController delegate;

    /**
     * Creates a legacy-path delegate around the v1 query controller.
     *
     * @param delegate primary query controller
     */
    QueryLegacyMvcController(QueryMvcController delegate) {
        this.delegate = delegate;
    }

    /**
     * Handles legacy {@code POST /query} requests.
     *
     * @param rawBody the raw request body
     * @param headers the HTTP headers
     * @param servletRequest the servlet request
     * @param response the servlet response
     * @return result from the delegate controller
     * @throws IOException on write errors
     */
    @PostMapping(AgentServicePaths.QUERY_LEGACY)
    @AuthorizedResource(resource = "query", action = "execute", resourceIdProperty = "conversationId")
    public SseEmitter queryLegacy(@RequestBody String rawBody, @RequestHeader HttpHeaders headers,
            jakarta.servlet.http.HttpServletRequest servletRequest, jakarta.servlet.http.HttpServletResponse response)
            throws IOException {
        return delegate.handleQuery(rawBody, headers, servletRequest, response);
    }
}

@RestControllerAdvice(assignableTypes = {QueryMvcController.class, QueryLegacyMvcController.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Order(Ordered.LOWEST_PRECEDENCE)
class QueryMvcExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(QueryMvcExceptionHandler.class);

    /**
     * Maps synchronous query execution failures to the stable JSON error contract.
     *
     * <p>Conversation busy conflicts (retryable) are reported as HTTP 409; other
     * failures fall back to the generic 500 contract.</p>
     *
     * @param error root runtime failure
     * @param request servlet request carrying conversation id attribute
     * @return JSON error response when conversation id is present
     */
    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<Map<String, Object>> handleExecutionFailure(RuntimeException error,
            jakarta.servlet.http.HttpServletRequest request) {
        Object attribute = request.getAttribute(QueryIngressSupport.CONVERSATION_ID_ATTRIBUTE);
        if (!(attribute instanceof String conversationId)) {
            throw error;
        }
        if (QueryIngressSupport.isConversationBusy(error)) {
            log.warn("Synchronous query busy for conversation_id={}", conversationId);
            return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                    .body(QueryIngressSupport.conversationBusy(conversationId));
        }
        log.error("Synchronous query failed for conversation_id={}", conversationId, error);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.APPLICATION_JSON)
                .body(QueryIngressSupport.agentExecutionFailed(conversationId));
    }
}
