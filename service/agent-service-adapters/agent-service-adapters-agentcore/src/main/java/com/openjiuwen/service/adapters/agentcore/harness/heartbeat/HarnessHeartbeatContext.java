/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.heartbeat;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Request context a heartbeat tool call runs in: the ingress channel, the session the
 * chat turn belongs to, its routing metadata and the execution mode.
 *
 * <p>Mirrors the context Python's {@code HeartbeatRuntimeBridge._send} reads: it
 * defaults the channel to {@code web}, requires a session, and falls back to the
 * {@code user_id} routing metadata when the caller carries none.</p>
 *
 * @param channelId ingress channel, {@code web} when unknown
 * @param sessionId current session id
 * @param metadata routing metadata, never null
 * @param mode execution mode of the current turn
 * @since 2026-12-31
 */
public record HarnessHeartbeatContext(String channelId, String sessionId, Map<String, Object> metadata, String mode) {

    /**
     * Normalizes null fields so the backend never dereferences a null context member.
     */
    public HarnessHeartbeatContext {
        channelId = channelId == null || channelId.isBlank() ? "web" : channelId.trim();
        sessionId = sessionId == null ? "" : sessionId.trim();
        metadata = metadata == null ? Map.of() : new LinkedHashMap<>(metadata);
        mode = mode == null ? "" : mode.trim();
    }

    /**
     * Returns the routing {@code user_id} of the request, or an empty string when it carries none.
     *
     * @return user id, never null
     */
    public String userId() {
        Object value = metadata.get("user_id");
        return value == null ? "" : String.valueOf(value).trim();
    }
}
