/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a.client;

import com.openjiuwen.service.adapters.common.concurrent.VirtualThreadSupport;
import com.openjiuwen.service.adapters.common.security.ExternalAuthProperties;
import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteInstanceCandidate;
import com.openjiuwen.service.app.controller.a2a.A2aErrorMetadata;
import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.security.ExternalTargetRef;

import jakarta.annotation.PreDestroy;

import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfig;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.A2AClientHTTPError;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.A2AException;
import org.a2aproject.sdk.spec.A2AServerException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Baseline {@link RemoteAgentCaller} using the official A2A SDK
 * {@code Client.builder(card).withTransport(JSONRPCTransport.class, config)} pattern.
 *
 * <p>Exposes a single {@link #callOutcome(RemoteCall, RemoteAgentCaller.EventObserver)}
 * entry point used by {@code RemoteInvocationBatchCoordinator} for both single-agent
 * and parallel batch remote invocations. Complete streaming events are forwarded to the
 * optional {@code eventObserver}; the structured {@link RemoteCallOutcome} carries
 * the terminal task state, the resolved business text, and any input-required
 * prompt back to the coordinator.
 *
 * <p>Structured failure handling: transport errors, timeouts, and premature
 * stream close complete the returned future exceptionally; the coordinator
 * translates them into per-member batch failures. Before the first remote
 * event, a silent stream is aborted by the transport-level first-event
 * watchdog and retryable transport faults rotate to the next candidate inside
 * a bounded total budget; after the first event the invocation stays on the
 * engaged instance and late events of abandoned attempts are dropped
 * (FEAT-062 P11).
 *
 * @since 0.1.0
 */
public class A2ARemoteAgentClient implements RemoteAgentCaller {
    /**
     * The prompt of the outcome the client returns in callback mode when the remote agent took the
     * work and will deliver the result by calling back. It is not a question of the remote agent.
     */
    public static final String CALLBACK_PENDING_PROMPT = "Remote callback pending";

    static final String CALLBACK_URL_METADATA = "runtime.a2a.callbackUrl";

    static final String CALLBACK_TOKEN_METADATA = "runtime.a2a.callbackToken";

    static final String CALLBACK_ID_METADATA = "runtime.a2a.callbackId";

    private static final Logger log = LoggerFactory.getLogger(A2ARemoteAgentClient.class);
    private static final int DEFAULT_IO_CONCURRENCY = 16;
    private static final int MAX_RETRY_ATTEMPTS = 3;
    private static final long CANCEL_POLL_INTERVAL_NANOS = 50_000_000L;

    /**
     * Admission business codes that mark a rejection as pre-acceptance: the
     * remote refused the send before creating a task, so a re-send cannot
     * duplicate side effects (issue #169).
     */
    private static final Set<String> PRE_ADMISSION_REJECTION_CODES = Set.of(
            TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE,
            TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED,
            TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED);

    /**
     * Extra wait on top of the attempt timeout in {@code awaitFirstEvent}: the
     * transport-level first-event watchdog is expected to fire first, so the
     * client-side wait is only a backstop for a lost watchdog signal.
     */
    private static final long FIRST_EVENT_BACKSTOP_MARGIN_MILLIS = 1_000L;

    private final A2ARemoteAgentCardRegistry registry;

    private final ExternalOutboundSecuritySupport securitySupport;

    private final RemoteTaskResultHook taskResultHook;

    private final Map<ClientCacheKey, Client> clientCache = new java.util.concurrent.ConcurrentHashMap<>();

    private final ExecutorService ioExecutor;

    private final CandidateSelector candidateSelector;

    /**
     * Fixed headers injected into every outbound remote call, merged under the
     * prepared authentication headers. Empty by default; set from
     * {@code openjiuwen.service.a2a.outbound-headers} at assembly time.
     */
    private volatile Map<String, String> outboundHeaders = Map.of();

    /**
     * Base delay for outbound transient-failure retries
     * (exponential backoff, {@value #MAX_RETRY_ATTEMPTS} retries). Doubles per attempt;
     * tests shrink it via reflection to keep the suite fast.
     */
    private volatile long retryBackoffBaseMillis = 200L;

    /**
     * Constructs the remote agent client with the default I/O concurrency.
     *
     * @param registry the remote agent card registry
     */
    public A2ARemoteAgentClient(A2ARemoteAgentCardRegistry registry) {
        this(registry, DEFAULT_IO_CONCURRENCY);
    }

    /**
     * Constructs a remote client with an executor for blocking SDK calls.
     *
     * @param registry the remote agent card registry
     * @param ioConcurrency maximum concurrent blocking SDK calls on JDK 17
     */
    public A2ARemoteAgentClient(A2ARemoteAgentCardRegistry registry, int ioConcurrency) {
        this(registry, ioConcurrency, null);
    }

    public A2ARemoteAgentClient(A2ARemoteAgentCardRegistry registry, int ioConcurrency,
            ExternalOutboundSecuritySupport securitySupport) {
        this(registry, ioConcurrency, securitySupport, new WeightedRandomCandidateSelector());
    }

    /**
     * Constructs a remote client with an explicit candidate selection strategy
     * for multi-instance weighted routing and failover.
     *
     * @param registry the remote agent card registry
     * @param ioConcurrency maximum concurrent blocking SDK calls on JDK 17
     * @param securitySupport outbound security support, or null for defaults
     * @param candidateSelector the instance candidate selection strategy
     */
    public A2ARemoteAgentClient(A2ARemoteAgentCardRegistry registry, int ioConcurrency,
            ExternalOutboundSecuritySupport securitySupport, CandidateSelector candidateSelector) {
        this(registry, ioConcurrency, securitySupport, candidateSelector, null);
    }

    /**
     * Constructs a remote client with an explicit candidate selection strategy
     * and an optional remote task result hook.
     *
     * @param registry the remote agent card registry
     * @param ioConcurrency maximum concurrent blocking SDK calls on JDK 17
     * @param securitySupport outbound security support, or null for defaults
     * @param candidateSelector the instance candidate selection strategy
     * @param taskResultHook the remote task result hook, or null for default extraction
     */
    public A2ARemoteAgentClient(A2ARemoteAgentCardRegistry registry, int ioConcurrency,
            ExternalOutboundSecuritySupport securitySupport, CandidateSelector candidateSelector,
            RemoteTaskResultHook taskResultHook) {
        if (ioConcurrency <= 0) {
            throw new IllegalArgumentException("ioConcurrency must be greater than zero");
        }
        this.registry = registry;
        this.securitySupport = securitySupport;
        this.candidateSelector = java.util.Objects.requireNonNull(candidateSelector,
                "candidateSelector must not be null");
        this.taskResultHook = taskResultHook;
        this.ioExecutor = newIoExecutor(ioConcurrency);
    }

    /**
     * Installs the fixed outbound headers merged into every remote call.
     *
     * @param headers header name/value pairs injected into outbound calls,
     *        never null; empty clears the injection
     */
    public void setOutboundHeaders(Map<String, String> headers) {
        this.outboundHeaders = headers == null || headers.isEmpty() ? Map.of() : Map.copyOf(headers);
    }

    private static ExecutorService newIoExecutor(int ioConcurrency) {
        if (VirtualThreadSupport.isSupported()) {
            return VirtualThreadSupport.newVirtualExecutor("a2a-remote-io",
                    (thread, error) -> log.error("Uncaught A2A remote I/O error thread={}", thread.getName(), error));
        }
        AtomicInteger threadIndex = new AtomicInteger();
        return new ThreadPoolExecutor(ioConcurrency, ioConcurrency, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(ioConcurrency), runnable -> {
                    Thread thread = new Thread(runnable, "a2a-remote-io-" + threadIndex.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((source, error) -> log
                            .error("Uncaught A2A remote I/O error thread={}", source.getName(), error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Parameter object bundling the result of {@link #prepareCall}.
     *
     * @param entry
     *            the resolved remote agent entry
     * @param params the built SDK send parameters
     * @param contextId
     *            the context/conversation ID
     */
    private record RemoteCallSetup(RemoteAgentEntry entry, MessageSendParams params, String contextId) {
    }

    /**
     * Parameter object bundling one invocation's coordinates for candidate
     * rotation.
     *
     * @param catalog the directory the entry came from
     * @param call the remote call coordinates
     * @param setup the prepared call setup
     * @param candidates the live instance candidates
     * @param firstEventSeen set once the first remote event arrives; locks rotation
     * @param eventConsumer the event consumer shared by all candidates
     * @param result the outcome future
     */
    private record InvocationContext(A2ARemoteAgentCardRegistry catalog, RemoteCall call, RemoteCallSetup setup,
            List<RemoteInstanceCandidate> candidates, AtomicBoolean firstEventSeen,
            BiConsumer<ClientEvent, AgentCard> eventConsumer, CompletableFuture<RemoteCallOutcome> result) {
    }

    private record TaskOutcome(String taskId, TaskState state, String statusText, Task task,
            AgentFailureDescriptor remoteFailure) {
    }

    /**
     * Resolves the remote agent entry and builds the SDK message.
     *
     * @param call remote call coordinates
     * @param entry target already resolved from the bound directory
     * @return the prepared call setup
     */
    private RemoteCallSetup prepareCall(RemoteCall call, RemoteAgentEntry entry) {
        var contextId = call.contextId() != null ? call.contextId() : java.util.UUID.randomUUID().toString();
        return new RemoteCallSetup(entry, buildSendParams(call, contextId), contextId);
    }

    static MessageSendParams buildSendParams(RemoteCall call, String contextId) {
        var messageBuilder = Message.builder().role(Message.Role.ROLE_USER).contextId(contextId)
                .parts(outboundParts(call)).metadata(call.messageMetadata());
        if (call.taskId() != null && !call.taskId().isBlank()) {
            messageBuilder.taskId(call.taskId());
        }
        Map<String, Object> paramsMetadata = paramsMetadata(call.metadata());
        var configurationBuilder = MessageSendConfiguration.builder().returnImmediately(false);
        callbackConfig(call, contextId)
                .ifPresent(config -> configurationBuilder.returnImmediately(true).taskPushNotificationConfig(config));
        return MessageSendParams.builder().message(messageBuilder.build()).configuration(configurationBuilder.build())
                .metadata(paramsMetadata).build();
    }

    /**
     * Outbound part assembly: the legacy text payload stays the
     * leading part; normalized non-text parts follow in order; additional text parts are
     * appended after them so files keep their position ahead of trailing context text.
     * A normalized text part carrying the same content as the leading message is skipped,
     * so the remote never receives the main text twice.
     * Inbound format is preserved (url in → FileWithUri out, raw in → FileWithBytes out).
     *
     * @param call the remote call carrying the normalized outbound parts
     * @return the assembled SDK parts with the leading text part
     */
    private static List<Part<?>> outboundParts(RemoteCall call) {
        List<Map<String, Object>> normalized = call.parts();
        if (normalized == null || normalized.isEmpty()) {
            return List.of(new TextPart(call.message()));
        }
        List<Part<?>> parts = new ArrayList<>(normalized.size() + 1);
        parts.add(new TextPart(call.message()));
        List<Part<?>> trailingText = new ArrayList<>();
        for (Map<String, Object> part : normalized) {
            Optional<Part<?>> mapped = toSdkPartOrEmpty(part);
            if (mapped.isEmpty()) {
                continue;
            }
            if (mapped.get() instanceof TextPart text) {
                if (!isDuplicateLeadingText(text, call.message())) {
                    trailingText.add(text);
                }
            } else {
                parts.add(mapped.get());
            }
        }
        parts.addAll(trailingText);
        return parts;
    }

    /**
     * Checks whether a normalized text part duplicates the leading message text,
     * so the duplicate can be dropped during outbound assembly.
     *
     * @param text the mapped trailing text part
     * @param message the leading message text
     * @return {@code true} when the trailing text repeats the leading message
     */
    private static boolean isDuplicateLeadingText(TextPart text, String message) {
        return text.text() != null && text.text().equals(message);
    }

    /**
     * Maps one normalized part to its SDK representation.
     *
     * @param part the normalized part map (kind + payload fields)
     * @return the SDK part, or empty for unsupported kinds / non-string text payloads
     */
    private static Optional<Part<?>> toSdkPartOrEmpty(Map<String, Object> part) {
        String kind = String.valueOf(part.get("kind"));
        Map<String, Object> metadata = part.get("metadata") instanceof Map<?, ?> rawMetadata
                ? castMetadata(rawMetadata)
                : null;
        switch (kind) {
        case "url":
            return Optional.of(new FilePart(new FileWithUri(nonBlankString(part.get("mediaType")),
                    nonBlankString(part.get("filename")), nonBlankString(part.get("url"))), metadata));
        case "raw":
            return Optional.of(new FilePart(new FileWithBytes(nonBlankString(part.get("mediaType")),
                    nonBlankString(part.get("filename")), String.valueOf(part.get("bytesBase64"))), metadata));
        case "data":
            return Optional.of(new DataPart(dataPayload(part), metadata));
        case "text":
            return part.get("text") instanceof String text ? Optional.of(new TextPart(text, metadata))
                    : Optional.empty();
        default:
            return Optional.empty();
        }
    }

    /**
     * Resolves the data part payload, keeping any JSON value type (map, list,
     * string, number, boolean) intact per the inbound contract; a missing/null
     * payload falls back to an empty object so the SDK constructor precondition
     * (non-null data) holds.
     *
     * @param part the normalized part map
     * @return the data payload value
     */
    private static Object dataPayload(Map<String, Object> part) {
        return part.get("data") == null ? Map.of() : part.get("data");
    }

    /**
     * Casts a raw metadata map into the string-keyed part metadata shape.
     *
     * @param rawMetadata the raw metadata map read from a normalized part
     * @return the metadata map typed for {@code Part} construction
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMetadata(Map<?, ?> rawMetadata) {
        return (Map<String, Object>) rawMetadata;
    }

    /**
     * Resolves an optional normalized part string field.
     *
     * @param value the raw field value
     * @return the non-blank string, or an empty string when absent/blank
     */
    private static String nonBlankString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : "";
    }

    private static Map<String, Object> paramsMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>(metadata);
        result.remove(CALLBACK_URL_METADATA);
        result.remove(CALLBACK_TOKEN_METADATA);
        result.remove(CALLBACK_ID_METADATA);
        return result;
    }

    private static Optional<TaskPushNotificationConfig> callbackConfig(RemoteCall call, String contextId) {
        Object rawUrl = call.metadata().get(CALLBACK_URL_METADATA);
        if (!(rawUrl instanceof String url) || url.isBlank()) {
            return Optional.empty();
        }
        String id = Optional.ofNullable(call.metadata().get(CALLBACK_ID_METADATA)).map(String::valueOf)
                .filter(value -> !value.isBlank()).orElse("push-" + contextId);
        String token = Optional.ofNullable(call.metadata().get(CALLBACK_TOKEN_METADATA)).map(String::valueOf)
                .filter(value -> !value.isBlank()).orElse(null);
        return Optional.of(TaskPushNotificationConfig.builder().id(id).url(url).token(token).build());
    }

    /**
     * Preserves the package-level test and extension hook for the default
     * client path: creates or retrieves the SDK client for the entry's first
     * instance candidate. Authentication headers are prepared on cache
     * creation, not on every request.
     *
     * @param catalog directory owning the transport configuration and cache entry
     * @param entry the registered remote agent entry
     * @param isStreaming whether the client should be in streaming mode
     * @return the SDK client
     */
    Client createClient(A2ARemoteAgentCardRegistry catalog, RemoteAgentEntry entry, boolean isStreaming) {
        return createClient(catalog, entry, isStreaming, entry.candidates().get(0));
    }

    private Client createClient(A2ARemoteAgentCardRegistry catalog, RemoteAgentEntry entry, boolean isStreaming,
            RemoteInstanceCandidate candidate) {
        AgentCard card = projectedCard(entry, candidate);
        ClientCacheKey key = new ClientCacheKey(catalog, entry.name(), candidate.url(), isStreaming,
                candidate.instanceId());
        return withApplicationClassLoader(() -> clientCache.computeIfAbsent(key,
                ignored -> Client.builder(card)
                        .clientConfig(new ClientConfig.Builder().setStreaming(isStreaming).build())
                        .withTransport(JSONRPCTransport.class,
                                new JSONRPCTransportConfig(createHttpClient(entry, candidate.url())))
                        .build()));
    }

    /**
     * Projects the entry card onto one instance candidate so the SDK client
     * targets the candidate's physical endpoint: both the legacy URL field and
     * the supported-interfaces list are rewritten to the candidate URL. When
     * the candidate already matches the card's own address the original card is
     * reused, keeping the cached-client identity stable for the static path.
     *
     * @param entry the registered remote agent entry
     * @param candidate the instance candidate to project onto
     * @return the card as seen by the SDK client for this candidate
     */
    private static AgentCard projectedCard(RemoteAgentEntry entry, RemoteInstanceCandidate candidate) {
        AgentCard card = entry.card();
        List<AgentInterface> interfaces = card.supportedInterfaces();
        if (interfaces != null && interfaces.size() == 1 && candidate.url().equals(interfaces.get(0).url())
                && candidate.url().equals(card.url())) {
            return card;
        }
        return AgentCard.builder(card).url(candidate.url())
                .supportedInterfaces(List.of(new AgentInterface(TransportProtocol.JSONRPC.asString(), candidate.url(),
                        null, "1.0")))
                .build();
    }

    /**
     * Builds the HTTP client for outbound A2A calls. Without target TLS, preserves
     * the SDK provider mechanism ({@link A2AHttpClientFactory#create()}); with target
     * TLS, adapts the prepared JDK client. Both paths inject propagation headers and
     * the fixed authentication headers supplied when the client is created.
     *
     * @param entry registered remote agent entry
     * @return the HTTP client to back the JSON-RPC transport
     */
    A2AHttpClient createHttpClient(RemoteAgentEntry entry) {
        return createHttpClient(entry, endpoint(entry.card()));
    }

    /**
     * Builds the HTTP client for outbound A2A calls to one target endpoint.
     * Without target TLS, preserves the SDK provider mechanism
     * ({@link A2AHttpClientFactory#create()}); with target TLS, adapts the
     * prepared JDK client. Both paths inject propagation headers and the fixed
     * authentication headers supplied when the client is created.
     *
     * @param entry registered remote agent entry
     * @param targetEndpoint the physical JSON-RPC endpoint the call targets
     * @return the HTTP client to back the JSON-RPC transport
     */
    A2AHttpClient createHttpClient(RemoteAgentEntry entry, String targetEndpoint) {
        long firstEventTimeoutMillis = TimeUnit.SECONDS.toMillis(Math.max(1, entry.timeoutSeconds()));
        if (securitySupport == null) {
            return new HeaderInjectingA2AHttpClient(A2AHttpClientFactory.create(), outboundHeaders,
                    firstEventTimeoutMillis);
        }
        ExternalTargetRef target = new ExternalTargetRef("A2A", entry.name(), targetEndpoint, 11);
        ExternalOutboundSecuritySupport.PreparedOutboundSecurity prepared = securitySupport.prepare(target, entry.tls(),
                new ExternalAuthProperties(), java.time.Duration.ofSeconds(Math.max(1, entry.timeoutSeconds())));
        if (prepared.authMaterial() != null && !prepared.authMaterial().queryParams().isEmpty()) {
            throw new IllegalStateException("A2A outbound authentication query parameters are not supported");
        }
        A2AHttpClient base = prepared.jdkHttpClient() == null ? A2AHttpClientFactory.create()
                : new JdkA2AHttpClient(prepared.jdkHttpClient());
        Map<String, String> headers = new java.util.LinkedHashMap<>(outboundHeaders);
        if (prepared.authMaterial() != null) {
            headers.putAll(prepared.authMaterial().headers());
        }
        return new HeaderInjectingA2AHttpClient(base, headers, firstEventTimeoutMillis);
    }

    /**
     * Preserves the package-level test and extension hook for the default client path.
     *
     * @return the SDK-selected client with propagation-header injection
     */
    static A2AHttpClient createHttpClient() {
        return new HeaderInjectingA2AHttpClient(A2AHttpClientFactory.create());
    }

    private static String endpoint(AgentCard card) {
        if (card.supportedInterfaces() == null || card.supportedInterfaces().isEmpty()) {
            throw new A2AClientException("No server interface available in the AgentCard");
        }
        // This client enables only JSON-RPC; match the SDK's first compatible interface and URL.
        return card.supportedInterfaces().stream()
                .filter(iface -> TransportProtocol.JSONRPC.asString().equals(iface.protocolBinding()))
                .findFirst().map(iface -> Utils.buildBaseUrl(iface, null))
                .orElseThrow(() -> new A2AClientException("No compatible transport found"));
    }

    private static <T> T withApplicationClassLoader(Supplier<T> action) {
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        ClassLoader applicationClassLoader = A2ARemoteAgentClient.class.getClassLoader();
        if (applicationClassLoader == null || original == applicationClassLoader) {
            return action.get();
        }
        try {
            // The A2A SDK discovers transports with ServiceLoader and the current
            // context class loader; common-pool threads may not see nested boot jars.
            thread.setContextClassLoader(applicationClassLoader);
            return action.get();
        } finally {
            thread.setContextClassLoader(original);
        }
    }

    /**
     * Calls a remote agent and preserves task routing and terminal-state details for
     * the runtime batch coordinator.
     *
     * @param call remote call coordinates
     * @param eventObserver observer for complete remote A2A events
     * @return structured remote outcome
     */
    @Override
    public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call,
            RemoteAgentCaller.EventObserver eventObserver) {
        return callOutcome(registry, call, eventObserver);
    }

    @Override
    public RemoteAgentCaller bindCatalog(A2ARemoteAgentCardRegistry catalog) {
        java.util.Objects.requireNonNull(catalog, "catalog");
        return (call, observer) -> callOutcome(catalog, call, observer);
    }

    private CompletableFuture<RemoteCallOutcome> callOutcome(A2ARemoteAgentCardRegistry catalog, RemoteCall call,
            RemoteAgentCaller.EventObserver eventObserver) {
        RemoteAgentEntry entry;
        try {
            entry = catalog.get(call.agentName())
                    .orElseThrow(() -> new IllegalStateException("Unknown remote agent: " + call.agentName()));
            if (entry.candidates().isEmpty()) {
                if (entry.hasDerivedCandidates()) {
                    // Static-compat view: the card itself carries no compatible transport;
                    // endpoint() always throws with the baseline error surface in that case.
                    endpoint(entry.card());
                }
                throw new IllegalStateException(
                        "Remote agent '" + call.agentName() + "' has no live instance candidate");
            }
        } catch (RuntimeException ex) {
            log.error("A2A remote call preparation failed agent={} streaming={} taskId={} contextId={}",
                    call.agentName(), call.isCallerStreaming(), call.taskId() != null ? call.taskId() : "new",
                    call.contextId(), ex);
            throw ex;
        } catch (Error error) {
            logRemoteError("call preparation", call, call.isCallerStreaming(), call.contextId(), error);
            throw error;
        }
        return callOutcome(catalog, call, eventObserver, entry);
    }

    private CompletableFuture<RemoteCallOutcome> callOutcome(A2ARemoteAgentCardRegistry catalog, RemoteCall call,
            RemoteAgentCaller.EventObserver eventObserver, RemoteAgentEntry entry) {
        boolean isStreaming = entry.isStreaming() && call.isCallerStreaming();
        RemoteCallSetup setup;
        try {
            setup = prepareCall(call, entry);
        } catch (RuntimeException ex) {
            log.error("A2A remote call preparation failed agent={} streaming={} taskId={} contextId={}",
                    call.agentName(), isStreaming, call.taskId() != null ? call.taskId() : "new", call.contextId(), ex);
            throw ex;
        } catch (Error error) {
            logRemoteError("call preparation", call, isStreaming, call.contextId(), error);
            throw error;
        }
        log.info("A2A call agent={} streaming={} taskId={} contextId={} textLen={} candidates={}", call.agentName(),
                isStreaming, call.taskId() != null ? call.taskId() : "new", setup.contextId,
                call.message() != null ? call.message().length() : 0, entry.candidates().size());
        CompletableFuture<RemoteCallOutcome> result = new CompletableFuture<>();
        result.orTimeout(remoteCallBudgetSeconds(setup.entry()), TimeUnit.SECONDS);
        createPrimaryClient(catalog, call, setup, isStreaming);
        AtomicBoolean firstEventSeen = new AtomicBoolean();
        BiConsumer<ClientEvent, AgentCard> eventConsumer = (event, ignoredCard) -> {
            firstEventSeen.set(true);
            try {
                handleClientEvent(event, result, eventObserver, hasTaskPushConfig(setup.params), isStreaming);
            } catch (RuntimeException ex) {
                log.error("A2A remote event failed agent={} streaming={} taskId={} contextId={}", call.agentName(),
                        isStreaming, call.taskId() != null ? call.taskId() : "new", setup.contextId, ex);
                result.completeExceptionally(ex);
            } catch (Error error) {
                logRemoteError("event", call, isStreaming, setup.contextId, error);
                result.completeExceptionally(error);
                throw error;
            }
        };
        submitInvocation(
                new InvocationContext(catalog, call, setup, entry.candidates(), firstEventSeen, eventConsumer, result));
        return result;
    }

    /**
     * Pre-creates the first-candidate SDK client on the calling thread so
     * client-creation failures surface synchronously like the single-candidate
     * baseline, and the first send reuses the warmed client cache.
     *
     * @param catalog directory owning the transport configuration and cache entry
     * @param call remote call coordinates
     * @param setup the prepared call setup
     * @param isStreaming whether the client should be in streaming mode
     */
    private void createPrimaryClient(A2ARemoteAgentCardRegistry catalog, RemoteCall call, RemoteCallSetup setup,
            boolean isStreaming) {
        try {
            createClient(catalog, setup.entry(), isStreaming);
        } catch (RuntimeException ex) {
            log.error("A2A remote client creation failed agent={} streaming={} taskId={} contextId={}",
                    call.agentName(), isStreaming, taskIdOf(call), setup.contextId(), ex);
            throw ex;
        } catch (LinkageError error) {
            logRemoteError("client creation", call, isStreaming, setup.contextId(), error);
            throw error;
        } catch (Error error) {
            logRemoteError("client creation", call, isStreaming, setup.contextId(), error);
            throw error;
        }
    }

    private void submitInvocation(InvocationContext ctx) {
        boolean isStreaming = ctx.setup().entry().isStreaming() && ctx.call().isCallerStreaming();
        try {
            AtomicReference<Future<?>> invocationTask = new AtomicReference<>(ioExecutor.submit(
                    A2APropagationHeaderRegistry.captureInvocation(() -> {
                        runInvocation(ctx, candidateSelector, isStreaming);
                        return null;
                    })));
            if (ctx.result().isDone()) {
                invocationTask.get().cancel(true);
            }
            cancelInvocationOnCompletion(ctx.result(), invocationTask);
        } catch (RejectedExecutionException ex) {
            ctx.result().completeExceptionally(ex);
        }
    }

    /**
     * Runs one invocation to completion: sweeps the instance candidates once per
     * round — every candidate gets one send per round, retryable failures move
     * on to the next candidate, an exhausted sweep backs off exponentially
     * before the next round — and never rotates after the first remote event,
     * because the task state is then bound to the engaged instance.
     *
     * @param ctx the invocation coordinates
     * @param selector the candidate selection strategy
     * @param isStreaming whether the invocation runs in streaming mode
     */
    private void runInvocation(InvocationContext ctx, CandidateSelector selector, boolean isStreaming) {
        int round = 0;
        while (true) {
            round++;
            RuntimeException failure = null;
            for (RemoteInstanceCandidate candidate : rotationOrder(ctx.candidates(), selector)) {
                Optional<RuntimeException> candidateFailure = tryCandidate(ctx, candidate, isStreaming);
                if (candidateFailure.isEmpty() || ctx.result().isDone()) {
                    return;
                }
                failure = candidateFailure.orElseThrow();
            }
            if (round > MAX_RETRY_ATTEMPTS || !awaitRetryBackoff(
                    new RetryContext(ctx.call(), isStreaming, ctx.setup().contextId(), ctx.result()), round, failure)) {
                log.error("A2A remote call failed agent={} streaming={} taskId={} contextId={} rounds={}",
                        ctx.call().agentName(), isStreaming, taskIdOf(ctx.call()), ctx.setup().contextId(), round,
                        failure);
                ctx.result().completeExceptionally(failure);
                return;
            }
        }
    }

    /** First-event synchronization state of one send attempt, shared by its callbacks and wait. */
    private record AttemptSync(CompletableFuture<Void> firstOrFailure, AtomicBoolean failureSeen,
            AtomicBoolean attemptActive) {
    }

    /**
     * Sends once to one candidate and waits for its first event or failure
     * before deciding: the wait lets a silent candidate be abandoned and the
     * next one tried inside the same invocation (FEAT-062 P11), while the
     * transport-level first-event watchdog supplies the abort signal for a
     * stream that never produces anything. Events of an abandoned attempt are
     * dropped by the per-attempt consumer, so a stale stream can neither
     * engage the result nor influence later attempts.
     *
     * @param ctx the invocation coordinates
     * @param candidate the instance candidate to send to
     * @param isStreaming whether the invocation runs in streaming mode
     * @return the retryable failure, or empty when settled
     */
    private Optional<RuntimeException> tryCandidate(InvocationContext ctx, RemoteInstanceCandidate candidate,
            boolean isStreaming) {
        AttemptSync sync = new AttemptSync(new CompletableFuture<>(), new AtomicBoolean(),
                new AtomicBoolean(true));
        BiConsumer<ClientEvent, AgentCard> attemptConsumer = (event, card) -> {
            if (!sync.attemptActive().get()) {
                log.debug("A2A abandoned attempt event dropped agent={} instance={} taskId={} contextId={}",
                        ctx.call().agentName(), candidate.instanceId(), taskIdOf(ctx.call()),
                        ctx.setup().contextId());
                return;
            }
            sync.firstOrFailure().complete(null);
            ctx.eventConsumer().accept(event, card);
        };
        try {
            Client client = clientFor(ctx, candidate, isStreaming);
            withApplicationClassLoader(() -> {
                client.sendMessage(ctx.setup().params(), List.of(attemptConsumer),
                        error -> handleStreamFailure(ctx, candidate, sync, error), null);
                return null;
            });
            return awaitFirstEvent(ctx, candidate, sync, isStreaming);
        } catch (Error error) {
            sync.attemptActive().set(false);
            logRemoteError("call", ctx.call(), isStreaming, ctx.setup().contextId(), error);
            ctx.result().completeExceptionally(error);
            throw error;
        } catch (RuntimeException ex) {
            sync.attemptActive().set(false);
            return classifyFailure(ctx, candidate, ex, isStreaming);
        }
    }

    /**
     * Waits for the attempt's first event or first failure. A timeout is the
     * defensive backstop for a watchdog that failed to deliver its synthesized
     * fault; a failure completion carries the normalized stream failure into
     * the shared classification path.
     *
     * @param ctx the invocation coordinates
     * @param candidate the instance candidate the attempt targets
     * @param sync the per-attempt first-event synchronization state
     * @param isStreaming whether the invocation runs in streaming mode
     * @return the retryable failure, or empty when settled
     */
    private Optional<RuntimeException> awaitFirstEvent(InvocationContext ctx, RemoteInstanceCandidate candidate,
            AttemptSync sync, boolean isStreaming) {
        long firstEventWaitMillis = TimeUnit.SECONDS.toMillis(Math.max(1, ctx.setup().entry().timeoutSeconds()))
                + FIRST_EVENT_BACKSTOP_MARGIN_MILLIS;
        try {
            sync.firstOrFailure().get(firstEventWaitMillis, TimeUnit.MILLISECONDS);
            return Optional.empty();
        } catch (TimeoutException timeout) {
            sync.attemptActive().set(false);
            if (!sync.failureSeen().compareAndSet(false, true)) {
                return Optional.empty();
            }
            return classifyFailure(ctx, candidate, firstEventBackstopFailure(ctx), isStreaming);
        } catch (ExecutionException execution) {
            sync.attemptActive().set(false);
            RuntimeException failure = execution.getCause() instanceof RuntimeException runtimeFailure
                    ? runtimeFailure
                    : new IllegalStateException("Remote attempt failed without a runtime failure cause", execution);
            return classifyFailure(ctx, candidate, failure, isStreaming);
        } catch (InterruptedException stopped) {
            sync.attemptActive().set(false);
            log.debug("A2A first-event wait interrupted agent={} instance={} taskId={} contextId={}",
                    ctx.call().agentName(), candidate.instanceId(), taskIdOf(ctx.call()), ctx.setup().contextId());
            return Optional.empty();
        }
    }

    /**
     * Handles one stream error callback of one attempt: the first failure wins
     * the race against the watchdog's synthesized fault and cancellation
     * cascades, failures before the first event wake the waiting send for
     * classification, and failures after the first event keep the existing
     * engaged-instance semantics (the result completes exceptionally without a
     * re-send).
     *
     * @param ctx the invocation coordinates
     * @param candidate the instance candidate the attempt targets
     * @param sync the per-attempt first-event synchronization state
     * @param error the stream error, or {@code null} on premature stream close
     */
    private void handleStreamFailure(InvocationContext ctx, RemoteInstanceCandidate candidate, AttemptSync sync,
            Throwable error) {
        if (!sync.failureSeen().compareAndSet(false, true)) {
            return;
        }
        RuntimeException failure = normalizeStreamFailure(ctx.call().agentName(), error);
        if (sync.firstOrFailure().completeExceptionally(failure)) {
            return;
        }
        completeOutcomeOnStreamEnd(ctx.call().agentName(), ctx.result(), failure);
    }

    private static RuntimeException normalizeStreamFailure(String agentName, Throwable error) {
        if (error == null) {
            return new IllegalStateException(
                    "Remote agent '" + agentName + "' closed the stream before a terminal event");
        }
        if (error instanceof RuntimeException runtimeFailure) {
            return runtimeFailure;
        }
        return new A2AClientException("Stream failure from remote agent '" + agentName + "'", error);
    }

    private RuntimeException firstEventBackstopFailure(InvocationContext ctx) {
        String message = "Remote agent '" + ctx.call().agentName() + "' sent no first event within "
                + ctx.setup().entry().timeoutSeconds() + "s";
        return new A2AClientException(message, new SocketTimeoutException(message));
    }

    /**
     * Computes the total wall-clock budget for one remote call: every candidate
     * gets up to one send per round with the configured attempt timeout, and
     * the exponential backoffs between rounds (base, 2x, 4x) are covered by
     * their exact sum as slack (FEAT-062 P11 §8: the total budget must not
     * equal the single-attempt timeout).
     *
     * @param entry the registered remote agent entry
     * @return the total budget in seconds
     */
    private long remoteCallBudgetSeconds(RemoteAgentEntry entry) {
        int candidateCount = Math.max(1, entry.candidates().size());
        long attemptSeconds = Math.max(1, entry.timeoutSeconds());
        long backoffSlackMillis = ((1L << MAX_RETRY_ATTEMPTS) - 1) * retryBackoffBaseMillis;
        return (MAX_RETRY_ATTEMPTS + 1) * candidateCount * attemptSeconds
                + TimeUnit.MILLISECONDS.toSeconds(backoffSlackMillis) + 1;
    }

    private Optional<RuntimeException> classifyFailure(InvocationContext ctx, RemoteInstanceCandidate candidate,
            RuntimeException failure, boolean isStreaming) {
        if (ctx.result().isDone()) {
            return Optional.empty();
        }
        if (ctx.firstEventSeen().get()) {
            log.error("A2A remote call failed on engaged instance agent={} instance={} streaming={} taskId={} "
                    + "contextId={}", ctx.call().agentName(), candidate.instanceId(), isStreaming,
                    taskIdOf(ctx.call()), ctx.setup().contextId(), failure);
            ctx.result().completeExceptionally(failure);
            return Optional.empty();
        }
        if (!isRetryableTransportFailure(failure)) {
            log.error("A2A remote call failed permanently agent={} instance={} streaming={} taskId={} contextId={}",
                    ctx.call().agentName(), candidate.instanceId(), isStreaming, taskIdOf(ctx.call()),
                    ctx.setup().contextId(), failure);
            ctx.result().completeExceptionally(failure);
            return Optional.empty();
        }
        log.warn("A2A remote instance failed transiently agent={} instance={} url={} taskId={} contextId={}",
                ctx.call().agentName(), candidate.instanceId(), candidate.url(), taskIdOf(ctx.call()),
                ctx.setup().contextId(), failure);
        return Optional.of(failure);
    }

    /**
     * Builds the per-round candidate order: a fresh weighted draw for the first
     * position, then the remaining candidates in catalog order.
     *
     * @param candidates the live candidates
     * @param selector the candidate selection strategy
     * @return the candidate order for one round
     */
    private static List<RemoteInstanceCandidate> rotationOrder(List<RemoteInstanceCandidate> candidates,
            CandidateSelector selector) {
        if (candidates.size() == 1) {
            return candidates;
        }
        RemoteInstanceCandidate first = selector.select(candidates);
        List<RemoteInstanceCandidate> order = new ArrayList<>(candidates.size());
        order.add(first);
        for (RemoteInstanceCandidate candidate : candidates) {
            if (candidate != first) {
                order.add(candidate);
            }
        }
        return order;
    }

    private Client clientFor(InvocationContext ctx, RemoteInstanceCandidate candidate, boolean isStreaming) {
        return createClient(ctx.catalog(), ctx.setup().entry(), isStreaming, candidate);
    }

    private static String taskIdOf(RemoteCall call) {
        return call.taskId() != null ? call.taskId() : "new";
    }

    /** Retry-time coordinates shared by the backoff sleeper and its callers (for logging/completion). */
    private record RetryContext(RemoteCall call, boolean isStreaming, String contextId,
            CompletableFuture<RemoteCallOutcome> result) {
    }

    /**
     * Classifies an {@code sendMessage} failure as transient (retryable) or permanent.
     *
     * <p>Only failures that guarantee the request was not accepted by the remote
     * are retried: transport-level faults (remote 5xx responses —
     * {@code A2AClientHTTPError} with status {@code >= 500}, bare or wrapped — and
     * connection faults: {@code A2AClientException} whose cause chain carries a
     * {@link ConnectException}, {@link HttpTimeoutException}, or
     * {@link SocketTimeoutException}), and pre-admission rejections: JSON-RPC
     * error envelopes whose {@code data.businessCode} is one of the admission
     * rejection codes ({@link TaskAdmissionService}). The streaming transport
     * parses a 503 rejection body into an {@code InternalError} envelope and
     * drops the HTTP status, so the businessCode is the only remaining signal
     * that the remote refused the send before creating a task (issue #169).</p>
     *
     * <p>Permanent failures fail fast: remote 4xx rejections, client argument errors,
     * JSON protocol errors, other JSON-RPC error envelopes (the remote accepted and
     * processed the send, so a re-send could duplicate the task), and server-side
     * business failures ({@link A2AServerException}). Unclassified
     * runtime failures are treated as permanent (conservative: no side-effect risk).</p>
     *
     * <p>Failures surfacing after the send returned enter this path only while
     * the attempt still waits for its first event (stream error callback or
     * watchdog fault): they classify exactly like send-time failures. Once the
     * attempt has seen a remote event, failures keep the engaged-instance
     * semantics — the result completes exceptionally without a re-send, so
     * partial-event duplication cannot occur.</p>
     *
     * @param failure the synchronous {@code sendMessage} failure
     * @return {@code true} when the failure is transient and the send may be retried
     */
    static boolean isRetryableTransportFailure(RuntimeException failure) {
        if (failure instanceof A2AClientHTTPError httpError) {
            return httpError.getCode() >= 500;
        }
        if (isPreAdmissionRejection(failure)) {
            return true;
        }
        // The JSON-RPC transport wraps I/O faults, HTTP status errors, and remote
        // JSON-RPC error envelopes alike in A2AClientException; the cause chain
        // tells them apart.
        return failure instanceof A2AClientException && hasTransportFaultCause(failure);
    }

    private static boolean isPreAdmissionRejection(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof A2AError error && isPreAdmissionRejectionCode(error)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPreAdmissionRejectionCode(A2AError error) {
        Integer code = error.getCode();
        if (code == null || code != A2AErrorCodes.INTERNAL.code() || error.getDetails() == null) {
            return false;
        }
        Object businessCode = error.getDetails().get("businessCode");
        return businessCode instanceof String text && PRE_ADMISSION_REJECTION_CODES.contains(text);
    }

    private static boolean hasTransportFaultCause(Throwable failure) {
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof A2AClientHTTPError httpError) {
                // the remote HTTP layer answered: its status decides
                return httpError.getCode() >= 500;
            }
            if (cause instanceof ConnectException || cause instanceof HttpTimeoutException
                    || cause instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Sleeps the exponential backoff slot before the next retry attempt. Returns
     * {@code false} (completing the future exceptionally with the original failure)
     * when the result future was completed or cancelled during the wait.
     *
     * @param retry the retry coordinates (call, mode, context, result future)
     * @param attempt the retry attempt number, starting at 1
     * @param failure the transient failure that triggered the retry
     * @return {@code true} to proceed with the retry, {@code false} when aborted
     */
    private boolean awaitRetryBackoff(RetryContext retry, int attempt, RuntimeException failure) {
        long backoffMillis = retryBackoffBaseMillis << (attempt - 1);
        log.warn("A2A remote transient failure agent={} streaming={} taskId={} contextId={} attempt={}/{} retryIn={}ms",
                retry.call().agentName(), retry.isStreaming(),
                retry.call().taskId() != null ? retry.call().taskId() : "new", retry.contextId(), attempt,
                MAX_RETRY_ATTEMPTS, backoffMillis, failure);
        // G.CON.10: cooperative cancellation — the sleeper periodically polls the
        // shared result future instead of relying on thread interruption; when the
        // future is already settled (cancelled or completed elsewhere) the retry
        // loop aborts and cleans up on its own.
        long deadline = System.nanoTime() + backoffMillis * 1_000_000L;
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) {
            if (retry.result().isDone()) {
                log.debug("A2A retry backoff aborted, result already settled");
                return false;
            }
            LockSupport.parkNanos(Math.min(remaining, CANCEL_POLL_INTERVAL_NANOS));
        }
        return true;
    }

    private static void cancelInvocationOnCompletion(CompletableFuture<?> result,
            AtomicReference<Future<?>> invocationTask) {
        result.whenComplete((outcome, error) -> {
            if (error != null || result.isCancelled()) {
                Future<?> submitted = invocationTask.get();
                if (submitted != null && !submitted.isDone()) {
                    submitted.cancel(true);
                }
            }
        });
    }

    private static boolean hasTaskPushConfig(MessageSendParams params) {
        return params.configuration() != null && params.configuration().taskPushNotificationConfig() != null;
    }

    private static void logRemoteError(String operation, RemoteCall call, boolean isStreaming, String contextId,
            Error error) {
        String reason = error instanceof LinkageError
                ? "class linkage or initialization error; check effective POM and dependency tree for version conflicts"
                : "error";
        log.error("A2A remote {} failed due to {} agent={} streaming={} taskId={} contextId={}", operation, reason,
                call.agentName(), isStreaming, call.taskId() != null ? call.taskId() : "new", contextId, error);
    }

    private void handleClientEvent(ClientEvent event, CompletableFuture<RemoteCallOutcome> result,
            RemoteAgentCaller.EventObserver eventObserver, boolean isCallbackMode, boolean isStreaming) {
        if (event instanceof TaskUpdateEvent tue) {
            if (tue.getUpdateEvent() instanceof TaskArtifactUpdateEvent aue) {
                if (!result.isDone() && eventObserver != null) {
                    eventObserver.onArtifact(aue);
                }
            } else if (tue.getUpdateEvent() instanceof TaskStatusUpdateEvent sue) {
                handleOutcomeStatus(sue, tue.getTask(), result, eventObserver, isCallbackMode);
            } else {
                log.debug("Unknown update event type: {}", tue.getUpdateEvent().getClass().getSimpleName());
            }
        } else if (event instanceof TaskEvent te) {
            handleOutcomeTask(te, result, eventObserver, isCallbackMode, isStreaming);
        } else if (event instanceof MessageEvent me) {
            handleOutcomeMessage(me, result);
        } else {
            log.debug("Unknown event type: {}", event.getClass().getSimpleName());
        }
    }

    private static boolean completeOutcomeOnStreamEnd(String agentName, CompletableFuture<?> result, Throwable error) {
        if (result.isDone()) {
            return false;
        }
        Throwable failure = error == null
                ? new IllegalStateException(
                        "Remote agent '" + agentName + "' closed the stream before a terminal event")
                : error;
        return result.completeExceptionally(failure);
    }

    private void handleOutcomeStatus(TaskStatusUpdateEvent event, Task task,
            CompletableFuture<RemoteCallOutcome> result, RemoteAgentCaller.EventObserver eventObserver,
            boolean isCallbackMode) {
        if (result.isDone()) {
            return;
        }
        TaskState state = event.status().state();
        if (eventObserver != null) {
            eventObserver.onStatus(event);
        }
        String statusText = event.status().message() != null ? extractText(event.status().message().parts()) : "";
        completeTaskOutcome(new TaskOutcome(event.taskId(), state, statusText, task,
                remoteFailure(event.status().message()).orElse(null)), result, isCallbackMode);
    }

    private void handleOutcomeTask(TaskEvent event, CompletableFuture<RemoteCallOutcome> result,
            RemoteAgentCaller.EventObserver eventObserver, boolean isCallbackMode, boolean isStreaming) {
        if (result.isDone()) {
            return;
        }
        Task task = event.getTask();
        TaskState state = task.status().state();
        if (isStreaming && eventObserver != null) {
            eventObserver.onStatus(new TaskStatusUpdateEvent(task.id(), task.status(), task.contextId(), Map.of()));
        }
        String statusText = task.status().message() != null ? extractText(task.status().message().parts()) : "";
        completeTaskOutcome(new TaskOutcome(task.id(), state, statusText, task,
                remoteFailure(task.status().message()).orElse(null)), result, isCallbackMode);
    }

    private void completeTaskOutcome(TaskOutcome outcome, CompletableFuture<RemoteCallOutcome> result,
            boolean isCallbackMode) {
        if (result.isDone()) {
            return;
        }
        if (isCallbackMode && !outcome.state().isFinal()) {
            result.complete(new RemoteCallOutcome(outcome.taskId(), TaskState.TASK_STATE_INPUT_REQUIRED,
                    "INPUT_REQUIRED", null, CALLBACK_PENDING_PROMPT));
            return;
        }
        if (outcome.state().isInterrupted()) {
            String inputPrompt = outcome.statusText().isBlank() ? "Remote agent requires input" : outcome.statusText();
            result.complete(new RemoteCallOutcome(outcome.taskId(), outcome.state(), resultCategory(outcome.state()),
                    null, inputPrompt));
            return;
        }
        if (!outcome.state().isFinal()) {
            return;
        }
        String resultText;
        if (outcome.state() == TaskState.TASK_STATE_COMPLETED) {
            resultText = A2aPartContent.extractTaskResult(outcome.task(), outcome.statusText(), taskResultHook);
        } else {
            String taskText = outcome.task() == null ? "" : A2aPartContent.extractTaskResult(outcome.task());
            resultText = outcome.statusText().isBlank() ? taskText : outcome.statusText();
        }
        result.complete(new RemoteCallOutcome(outcome.taskId(), outcome.state(), resultCategory(outcome.state()),
                resultText, null, outcome.remoteFailure(), outcome.state() == TaskState.TASK_STATE_COMPLETED
                        ? A2aPartContent.extractTaskResponseMetadata(outcome.task()) : Map.of()));
    }

    private void handleOutcomeMessage(MessageEvent event, CompletableFuture<RemoteCallOutcome> result) {
        if (result.isDone() || event.getMessage() == null) {
            return;
        }
        Message message = event.getMessage();
        result.complete(new RemoteCallOutcome(message.taskId(), TaskState.TASK_STATE_COMPLETED, "COMPLETED",
                A2aPartContent.extract(message.parts()), null, null,
                A2aPartContent.extractResponseMetadata(message.metadata())));
    }

    /**
     * Closes cached SDK transports and stops the I/O executor.
     */
    @PreDestroy
    public void shutdown() {
        ioExecutor.shutdownNow();
        Set<Client> clients = new LinkedHashSet<>(clientCache.values());
        clientCache.clear();
        clients.forEach(client -> {
            try {
                client.close();
            } catch (A2AException | IllegalStateException ex) {
                log.warn("Failed to close cached A2A client", ex);
            }
        });
    }

    private record ClientCacheKey(A2ARemoteAgentCardRegistry catalog, String agentName, String endpoint,
            boolean isStreaming, String instanceId) {
    }

    static String resultCategory(TaskState state) {
        if (state == TaskState.TASK_STATE_COMPLETED) {
            return "COMPLETED";
        }
        if (state.isInterrupted()) {
            return "INPUT_REQUIRED";
        }
        if (state == TaskState.TASK_STATE_FAILED) {
            return "REMOTE_BUSINESS_FAILURE";
        }
        return "REMOTE_" + state.name().replaceFirst("^TASK_STATE_", "");
    }

    private static String extractText(List<Part<?>> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Part<?> p : parts) {
            if (p instanceof TextPart tp) {
                sb.append(tp.text());
            }
        }
        return sb.toString();
    }

    private static Optional<AgentFailureDescriptor> remoteFailure(Message message) {
        return message == null ? Optional.empty() : A2aErrorMetadata.decode(message.metadata());
    }
}
