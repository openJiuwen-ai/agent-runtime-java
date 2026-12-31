/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One request envelope sent by the gateway over the WebSocket.
 *
 * <p>Only the fields used in phase one are modelled. The compatibility keys listed in the gateway's E2A
 * specification (section 9) are resolved when the envelope is {@linkplain #fromMap(Map) decoded}, so callers
 * always read the canonical field: {@code channel_id} becomes {@code channel}, {@code req_method} becomes
 * {@code method}, a top-level {@code metadata} object merges into the channel context, a {@code binding} object
 * is recorded as migrated provenance, and a top-level {@code payload} object merges into {@code params}.
 *
 * @param protocolVersion value of {@code protocol_version}
 * @param requestId correlation id echoed back on every response frame
 * @param sessionId session the request belongs to
 * @param channel ingress name, for example {@code web}
 * @param userId owner of the session, used for ownership checks
 * @param method RPC name
 * @param params business parameters, never null
 * @param isStream whether the gateway expects a streamed answer
 * @param timestamp request time as text, null when absent
 * @param identityOrigin who raised the request
 * @param provenance source information, never null
 * @param channelContext routing context merged from {@code channel_context} and legacy {@code metadata}
 * @since 2026-12-18
 */
public record E2AEnvelope(String protocolVersion, String requestId, String sessionId, String channel, String userId,
        String method, Map<String, Object> params, boolean isStream, String timestamp, IdentityOrigin identityOrigin,
        Map<String, Object> provenance, Map<String, Object> channelContext) {
    /**
     * Create an envelope with normalized collections.
     *
     * @param protocolVersion value of {@code protocol_version}
     * @param requestId correlation id
     * @param sessionId session id
     * @param channel ingress name
     * @param userId user id
     * @param method RPC name
     * @param params business parameters
     * @param isStream streamed answer flag
     * @param timestamp request time
     * @param identityOrigin origin of the request
     * @param provenance source information
     * @param channelContext routing context
     */
    public E2AEnvelope {
        protocolVersion = protocolVersion == null || protocolVersion.isBlank() ? E2AConstants.PROTOCOL_VERSION
                : protocolVersion;
        params = params == null ? new LinkedHashMap<>() : params;
        identityOrigin = identityOrigin == null ? IdentityOrigin.USER : identityOrigin;
        provenance = provenance == null ? new LinkedHashMap<>() : provenance;
        channelContext = channelContext == null ? new LinkedHashMap<>() : channelContext;
    }

    /** Provenance key that holds the migrated legacy {@code binding} value. */
    private static final String MIGRATED_FROM_BINDING = "migrated_from_binding";

    /** Provenance key of the source protocol. */
    private static final String KEY_SOURCE_PROTOCOL = "source_protocol";

    /**
     * Decode an envelope from a JSON object.
     *
     * @param data decoded JSON object, must not be null
     * @return the envelope
     * @throws IllegalArgumentException when {@code data} is not a request envelope
     */
    public static E2AEnvelope fromMap(Map<String, Object> data) {
        if (data == null) {
            throw new IllegalArgumentException("envelope is null");
        }
        Object methodRaw = data.get("method");
        if (methodRaw == null) {
            methodRaw = data.get("req_method");
        }
        Object channelRaw = data.get("channel");
        if (channelRaw == null) {
            channelRaw = data.get("channel_id");
        }
        Map<String, Object> channelContext = WireValues.objectMap(data.get("channel_context"));
        Object metadataRaw = data.get("metadata");
        if (metadataRaw instanceof Map<?, ?> metadata) {
            for (Map.Entry<?, ?> entry : metadata.entrySet()) {
                channelContext.putIfAbsent(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        if (data.get("app_id") != null && !channelContext.containsKey("app_id")) {
            channelContext.put("app_id", data.get("app_id"));
        }
        if (data.get("agent_ref") instanceof Map<?, ?> agentRef && !channelContext.containsKey("agent_ref")) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : agentRef.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            channelContext.put("agent_ref", copy);
        }
        Map<String, Object> provenance = WireValues.objectMap(data.get("provenance"));
        migrateLegacyBinding(data.get("binding"), provenance);
        Map<String, Object> params = WireValues.objectMap(data.get("params"));
        Object payloadRaw = data.get("payload");
        if (payloadRaw instanceof Map<?, ?> payload) {
            for (Map.Entry<?, ?> entry : payload.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (!params.containsKey(key) && value != null && !WireValues.isEmpty(value)) {
                    params.put(key, value);
                }
            }
        }
        String timestamp = WireValues.timestamp(data.get("timestamp"));
        return new E2AEnvelope(WireValues.text(data.get("protocol_version")), WireValues.text(data.get("request_id")),
                WireValues.text(data.get("session_id")), WireValues.text(channelRaw),
                WireValues.text(data.get("user_id")), WireValues.text(methodRaw), params,
                WireValues.truthy(data.get("is_stream"), false), timestamp,
                IdentityOrigin.fromRaw(data.get("identity_origin"), IdentityOrigin.USER), provenance, channelContext);
    }

    /**
     * Migrate the legacy {@code binding} field into the provenance. The field names the protocol the request
     * was written for before it reached the gateway, so it is kept as text and it corrects the recorded source
     * protocol. Nothing is done when the provenance already carries the migrated value.
     *
     * @param binding raw value of the field, may be null
     * @param provenance provenance being built, modified in place
     */
    private static void migrateLegacyBinding(Object binding, Map<String, Object> provenance) {
        if (binding == null || provenance.containsKey(MIGRATED_FROM_BINDING)) {
            return;
        }
        Object legacy = binding instanceof Map<?, ?> map && map.containsKey("value") ? map.get("value") : binding;
        String migrated = legacy == null ? "" : String.valueOf(legacy);
        provenance.put(MIGRATED_FROM_BINDING, migrated);
        if (!E2AConstants.SOURCE_PROTOCOL_E2A.equals(provenance.get(KEY_SOURCE_PROTOCOL))) {
            return;
        }
        String corrected;
        switch (migrated) {
            case E2AConstants.SOURCE_PROTOCOL_ACP -> corrected = E2AConstants.SOURCE_PROTOCOL_ACP;
            case E2AConstants.SOURCE_PROTOCOL_A2A -> corrected = E2AConstants.SOURCE_PROTOCOL_A2A;
            default -> corrected = E2AConstants.SOURCE_PROTOCOL_E2A;
        }
        provenance.put(KEY_SOURCE_PROTOCOL, corrected);
    }

    /**
     * Encode the envelope to its wire form. Absent optional fields are left out.
     *
     * @return an insertion ordered map ready for JSON encoding
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocol_version", protocolVersion);
        if (requestId != null) {
            out.put("request_id", requestId);
        }
        if (sessionId != null) {
            out.put("session_id", sessionId);
        }
        if (channel != null) {
            out.put("channel", channel);
        }
        if (userId != null) {
            out.put("user_id", userId);
        }
        if (method != null) {
            out.put("method", method);
        }
        out.put("params", params);
        out.put("is_stream", isStream);
        if (timestamp != null) {
            out.put("timestamp", timestamp);
        }
        out.put("identity_origin", identityOrigin.value());
        if (!provenance.isEmpty()) {
            out.put("provenance", provenance);
        }
        if (!channelContext.isEmpty()) {
            out.put("channel_context", channelContext);
        }
        return out;
    }
}