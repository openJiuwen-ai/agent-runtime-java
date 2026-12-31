/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * Delivers frames the server initiates to the connected gateway.
 *
 * <p>A request answers on the channel the dispatcher hands out. Work that no
 * request started, such as a scheduled task that became due, has no such
 * channel; it reaches the gateway through this class instead. The frame is the
 * ordinary response wire form plus the two keys the gateway's push path reads:
 * {@code metadata._jiuwenswarm_server_push} marks the frame as a push, and
 * {@code session_id} names the session it belongs to. That is the shape the
 * Python AgentServer sends for {@code send_push}, so the gateway handles both
 * the same way.
 *
 * @since 2026-12-23
 */
public class E2AServerPush {
    /** Metadata key that marks a frame as a server push. */
    public static final String SERVER_PUSH_METADATA_KEY = "_jiuwenswarm_server_push";

    private static final Logger log = LoggerFactory.getLogger(E2AServerPush.class);

    private final ConcurrentMap<String, Consumer<String>> sinks = new ConcurrentHashMap<>();

    /**
     * Registers the frame writer of one gateway connection.
     *
     * @param connectionId id of the connection
     * @param sink writer that sends one encoded frame
     */
    public void register(String connectionId, Consumer<String> sink) {
        sinks.put(connectionId, sink);
    }

    /**
     * Forgets a closed connection.
     *
     * @param connectionId id of the connection
     */
    public void unregister(String connectionId) {
        sinks.remove(connectionId);
    }

    /**
     * Returns whether at least one gateway is connected.
     *
     * @return true when a push can be delivered
     */
    public boolean isConnected() {
        return !sinks.isEmpty();
    }

    /**
     * Sends a frame to every connected gateway.
     *
     * @param frame the frame to deliver
     * @param sessionId session the frame belongs to, null for a frame that belongs to none
     * @param metadata additional metadata of the frame, may be null
     * @return number of gateways that accepted the frame
     */
    public int push(E2AResponse frame, String sessionId, Map<String, Object> metadata) {
        return push(frame, sessionId, metadata, null);
    }

    /**
     * Sends a frame carrying routing metadata and an optional top-level agent reference.
     *
     * @param frame the frame to deliver
     * @param sessionId session the frame belongs to, null for a frame that belongs to none
     * @param metadata additional metadata of the frame, may be null
     * @param agentRef optional {@code {mode, id}} agent reference
     * @return number of gateways that accepted the frame
     */
    public int push(E2AResponse frame, String sessionId, Map<String, Object> metadata,
            Map<String, Object> agentRef) {
        Map<String, Object> wire = new LinkedHashMap<>(frame.toMap());
        Map<String, Object> merged = new LinkedHashMap<>();
        if (metadata != null) {
            merged.putAll(metadata);
        }
        merged.put(SERVER_PUSH_METADATA_KEY, true);
        wire.put("metadata", merged);
        if (sessionId != null && !sessionId.isBlank()) {
            wire.put("session_id", sessionId);
        }
        if (agentRef != null && !agentRef.isEmpty()) {
            wire.put("agent_ref", agentRef);
        }
        String text = E2AJson.write(wire);
        int delivered = 0;
        for (Map.Entry<String, Consumer<String>> entry : sinks.entrySet()) {
            try {
                entry.getValue().accept(text);
                delivered++;
            } catch (IllegalStateException | IllegalArgumentException error) {
                log.warn("server push failed, connection={} request_id={}", entry.getKey(), frame.requestId(),
                        error);
            }
        }
        return delivered;
    }

    /**
     * Returns the number of connected gateways.
     *
     * @return number of connected gateways
     */
    public int connectionCount() {
        return sinks.size();
    }
}
