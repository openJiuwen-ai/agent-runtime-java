/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.cron;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Request context a cron tool call runs in: the ingress channel, the session the
 * chat turn belongs to, its routing metadata and the execution mode.
 *
 * @param channelId ingress channel, {@code web} when unknown
 * @param sessionId current session id
 * @param metadata routing metadata, never null
 * @param mode execution mode of the current turn
 * @since 2026-12-24
 */
public record HarnessCronContext(String channelId, String sessionId, Map<String, Object> metadata, String mode) {

    /**
     * Normalizes null fields so the backend never dereferences a null context member.
     */
    public HarnessCronContext {
        channelId = channelId == null || channelId.isBlank() ? "web" : channelId.trim();
        sessionId = sessionId == null ? "" : sessionId.trim();
        metadata = metadata == null ? Map.of() : new LinkedHashMap<>(metadata);
        mode = mode == null ? "" : mode.trim();
    }
}
