/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import com.openjiuwen.service.e2a.wire.E2AEnvelope;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The protocol-neutral request the dispatcher hands to the handler.
 *
 * <p>Both transports converge on this type (design D6, invariant I8): the WebSocket ingress and the HTTP ingress
 * each build one context per request and the dispatcher routes on {@link #method()} alone. The dispatcher never
 * learns which transport carried the request.
 *
 * <p>The context carries the identity triple the protocol layer never interprets: the HTTP ingress fills it
 * with the raw {@code X-Group-Id}, {@code X-Bot-Id} and {@code X-User-Id} header values, all three null when
 * every header is absent; the WebSocket ingress fills it with {@code null}, meaning the request carries no
 * identity at all (protocol design v1.16, section 5.9). The instance decides from this field whether the
 * request resolves to a tenant directory or the personal fixed paths; the protocol layer never normalizes the
 * values nor computes the tenant key.
 *
 * @param method RPC name as written on the wire
 * @param params business parameters, never null
 * @param sessionId session the request belongs to, null for session.create and session.list
 * @param requestId correlation id, null only when the gateway omitted it
 * @param userId owner of the session, never null
 * @param channel ingress name such as web, null when absent
 * @param isStream whether the gateway asked for a streamed answer
 * @param metadata routing metadata copied from the envelope, never null
 * @param tenantIdentity raw identity triple of an HTTP request, null for a WebSocket request
 * @since 2026-12-18
 */
public record E2ARequestContext(String method, Map<String, Object> params, String sessionId, String requestId,
        String userId, String channel, boolean isStream, Map<String, Object> metadata,
        TenantIdentity tenantIdentity) {
    /** User id used when the gateway omitted one. */
    public static final String ANONYMOUS_USER = "anonymous";

    /** Key of the session id inside the business parameters. */
    public static final String SESSION_ID_KEY = "session_id";

    /** Channel recorded when the gateway omitted one. */
    private static final String DEFAULT_CHANNEL = "default";

    /** Keys copied from params into metadata when present. */
    private static final String[] METADATA_KEYS = {"mode", "work_mode", "sub_mode", "project_id", "project_dir",
        "workspace_dir", "model_name", "model_revision", "channel_policy_revision", "model_tool_revision",
        "skill_revision", "runtime_revision"};

    public E2ARequestContext {
        params = params == null ? new LinkedHashMap<>() : params;
        metadata = metadata == null ? new LinkedHashMap<>() : metadata;
    }

    /**
     * The construction form the personal edition uses: no identity, equivalent to the WebSocket ingress.
     * Callers and tests written before the tenant resolution keep compiling unchanged (protocol design v1.16).
     *
     * @param method RPC name as written on the wire
     * @param params business parameters, may be null
     * @param sessionId session the request belongs to, may be null
     * @param requestId correlation id, may be null
     * @param userId owner of the session
     * @param channel ingress name, may be null
     * @param isStream whether the gateway asked for a streamed answer
     * @param metadata routing metadata, may be null
     */
    public E2ARequestContext(String method, Map<String, Object> params, String sessionId, String requestId,
            String userId, String channel, boolean isStream, Map<String, Object> metadata) {
        this(method, params, sessionId, requestId, userId, channel, isStream, metadata, null);
    }

    /**
     * Build the context of a request that arrived over the WebSocket. The session id is repeated inside
     * {@code params}, so a handler reads it from one place whichever transport carried the request. The
     * WebSocket carries no identity headers, so the context records none.
     *
     * @param envelope decoded envelope
     * @return the context
     */
    public static E2ARequestContext fromEnvelope(E2AEnvelope envelope) {
        String userId = envelope.userId() == null ? ANONYMOUS_USER : envelope.userId();
        Map<String, Object> metadata = buildMetadata(envelope);
        Map<String, Object> params = new LinkedHashMap<>(envelope.params());
        if (envelope.sessionId() != null) {
            params.putIfAbsent(SESSION_ID_KEY, envelope.sessionId());
        }
        return new E2ARequestContext(envelope.method(), params, envelope.sessionId(), envelope.requestId(),
                userId, envelope.channel(), envelope.isStream(), metadata, null);
    }

    private static Map<String, Object> buildMetadata(E2AEnvelope envelope) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", envelope.requestId());
        metadata.put("channel_id", envelope.channel() == null ? DEFAULT_CHANNEL : envelope.channel());
        for (String key : METADATA_KEYS) {
            Object value = envelope.params().get(key);
            if (value != null) {
                metadata.put(key, value);
            }
        }
        return metadata;
    }

    /**
     * The raw identity triple of an HTTP request: the three header values exactly as the gateway sent them,
     * not stripped, not defaulted. A missing header is {@code null}; all three are null when the gateway sent
     * none, and the instance then computes the key of {@code "default::default::default"}. The record is
     * immutable and never re-enters an answer; its user is named only in the turn start and agent creation log
     * lines, which correspond to the lines the Python kernel writes as well.
     *
     * @param groupId raw {@code X-Group-Id}, null when the header is absent
     * @param botId raw {@code X-Bot-Id}, null when the header is absent
     * @param userId raw {@code X-User-Id}, null when the header is absent
     * @since 2026-12-21
     */
    public record TenantIdentity(String groupId, String botId, String userId) {
        /**
         * Empty identity used when the gateway supplied no identity headers.
         */
        public static final TenantIdentity EMPTY = new TenantIdentity(null, null, null);
    }
}
