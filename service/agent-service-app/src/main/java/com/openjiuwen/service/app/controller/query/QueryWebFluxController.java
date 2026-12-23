/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryRequest;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizedResource;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeInputBoundaryFactory;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WebFlux stack Query controller ({@code POST /v1/query/reactive}).
 *
 * @since 0.1.0
 */
@RestController
@ConditionalOnClass(name = "reactor.core.publisher.Flux")
@ConditionalOnProperty(name = QueryIngressSupport.WEBFLUX_ENABLED_PROPERTY, havingValue = "true")
public class QueryWebFluxController {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QueryWebFluxController.class);

    private final ObjectProvider<ServeOrchestrator> orchestratorProvider;

    private final ObjectProvider<AgentReadiness> readinessProvider;

    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostedIngressResolver hostedResolver;

    private final ObjectProvider<ServeInputBoundaryFactory> inputBoundaryProvider;

    /**
     * Creates the reactive controller with its standard query dependencies.
     *
     * @param orchestratorProvider query orchestrator provider
     * @param readinessProvider agent readiness provider
     * @param objectMapper JSON mapper
     */
    public QueryWebFluxController(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, ObjectMapper objectMapper) {
        this(orchestratorProvider, readinessProvider, objectMapper, null);
    }

    /**
     * Creates the reactive controller with the optional input boundary extension.
     *
     * @param orchestratorProvider query orchestrator provider
     * @param readinessProvider agent readiness provider
     * @param objectMapper JSON mapper
     * @param inputBoundaryProvider optional input boundary provider
     */
    @Autowired
    public QueryWebFluxController(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, ObjectMapper objectMapper,
            ObjectProvider<ServeInputBoundaryFactory> inputBoundaryProvider) {
        this.orchestratorProvider = orchestratorProvider;
        this.readinessProvider = readinessProvider;
        this.objectMapper = objectMapper;
        this.inputBoundaryProvider = inputBoundaryProvider;
    }

    /**
     * Handles reactive query requests on {@code /v1/query/reactive}.
     *
     * @param request the query request body
     * @param headers the HTTP headers
     * @return the response mono
     */
    @PostMapping(AgentServicePaths.QUERY_V1_REACTIVE)
    @AuthorizedResource(resource = "query", action = "execute", resourceIdProperty = "conversationId")
    public reactor.core.publisher.Mono<ResponseEntity<?>> queryReactive(@RequestBody QueryRequest request,
            @RequestHeader HttpHeaders headers) {
        return handleQuery(request, headers);
    }

    private reactor.core.publisher.Mono<ResponseEntity<?>> handleQuery(QueryRequest request, HttpHeaders headers) {
        QueryIngressSupport.ValidationResult validation = QueryIngressSupport.validateAndBuild(request, headers);
        if (!validation.isValid()) {
            return reactor.core.publisher.Mono
                    .just(ResponseEntity.status(validation.errorStatus()).body(validation.errorBody()));
        }
        buildMetadata(validation.serveRequest(), request, headers);
        if (!isAgentReady()) {
            return reactor.core.publisher.Mono.just(
                    ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(QueryIngressSupport.agentNotReady()));
        }
        ServeOrchestrator orchestrator;
        try {
            if (hostedResolver == null) {
                orchestrator = orchestratorProvider.getIfAvailable();
            } else {
                var target = hostedResolver.resolveOrDefault(request.getAgentId());
                if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                        instanceof org.springframework.web.context.request.ServletRequestAttributes attributes) {
                    HostedIngressResolver.selected(attributes.getRequest(), target);
                }
                orchestrator = target.orchestrator();
            }
        } catch (HostedIngressResolver.SelectionException error) {
            return reactor.core.publisher.Mono.just(ResponseEntity.status(error.status())
                    .body(Map.of("type", "error", "error", error.getMessage(), "reason", error.reason())));
        }
        if (orchestrator == null) {
            return reactor.core.publisher.Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(QueryIngressSupport.serviceUnavailable()));
        }
        if (inputBoundaryProvider != null) {
            validation.serveRequest().setInputTurnContext(inputBoundaryProvider.getIfAvailable());
        }
        if (request.isStream()) {
            reactor.core.publisher.Flux<ServerSentEvent<String>> flux = reactor.core.publisher.Flux
                    .create(sink -> streamQuery(orchestrator, validation.serveRequest(), sink));
            return reactor.core.publisher.Mono.just(ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform")
                    .header(HttpHeaders.CONNECTION, "keep-alive").header("X-Accel-Buffering", "no").body(flux));
        }
        String conversationId = validation.serveRequest().getConversationId();
        return executeSyncQuery(orchestrator, validation.serveRequest(), conversationId);
    }

    /**
     * Runs the synchronous query and maps failures to the stable error contracts
     * (conversation busy as HTTP 409, other failures as HTTP 500).
     *
     * @param orchestrator the resolved orchestrator to query
     * @param serveRequest the validated serve request
     * @param conversationId the conversation identifier for error contracts
     * @return the response mono carrying the query result or the error body
     */
    private reactor.core.publisher.Mono<ResponseEntity<?>> executeSyncQuery(ServeOrchestrator orchestrator,
            ServeRequest serveRequest, String conversationId) {
        return reactor.core.publisher.Mono.fromSupplier(() -> orchestrator.query(serveRequest))
                .<ResponseEntity<?>>map(
                        response -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response))
                .onErrorResume(RuntimeException.class, error -> {
                    if (QueryIngressSupport.isConversationBusy(error)) {
                        log.warn("Synchronous query busy for conversation_id={}", conversationId);
                        return reactor.core.publisher.Mono.just(ResponseEntity.status(HttpStatus.CONFLICT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(QueryIngressSupport.conversationBusy(conversationId)));
                    }
                    log.error("Synchronous query failed for conversation_id={}", conversationId, error);
                    return reactor.core.publisher.Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(QueryIngressSupport.agentExecutionFailed(conversationId)));
                });
    }

    private boolean isAgentReady() {
        AgentReadiness readiness = readinessProvider.getIfAvailable();
        return readiness == null || readiness.isAgentLoaded();
    }

    private void streamQuery(ServeOrchestrator orchestrator, com.openjiuwen.service.spec.dto.ServeRequest serveRequest,
            reactor.core.publisher.FluxSink<ServerSentEvent<String>> sink) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        sink.onCancel(() -> cancelled.set(true));
        sink.onDispose(() -> cancelled.set(true));
        orchestrator.streamQuery(serveRequest, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (isCancelled()) {
                    return;
                }
                try {
                    sink.next(ServerSentEvent.builder(QuerySseSupport.toSseData(chunk, objectMapper)).build());
                } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
                    cancelled.set(true);
                    throw new CancellationException(ex.getMessage());
                }
            }

            @Override
            public void onError(Throwable error) {
                if (!isCancelled()) {
                    log.error("Stream query failed for conversation_id={}", serveRequest.getConversationId(), error);
                    sink.error(error);
                }
            }

            @Override
            public void onComplete() {
                if (!isCancelled()) {
                    sink.complete();
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get() || sink.isCancelled();
            }
        });
    }

    void buildMetadata(ServeRequest sr, QueryRequest request, HttpHeaders headers) {
        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("conversation_id", request.getConversationId());
        bodyMap.put("stream", request.isStream());
        if (request.getMessage() != null) {
            bodyMap.put("message", request.getMessage());
        }
        sr.setMetadata(
                QueryIngressSupport.buildMetadata(headers, Map.of(), AgentServicePaths.QUERY_V1_REACTIVE, bodyMap));
    }
}
