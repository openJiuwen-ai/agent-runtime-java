/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Encodes and decodes the frames exchanged with the gateway over WebSocket.
 *
 * <p>Only the E2A shapes are handled. The legacy fallback path of the private repository, which hid an
 * unencodable legacy payload inside {@code metadata}, is not migrated: the official gateway has no such
 * convention (design non-requirement N7).
 *
 * @since 2026-12-18
 */
public final class WireCodec {

    /** {@code type} of the first frame sent on a WebSocket connection. */
    public static final String CONNECTION_ACK_EVENT = "connection.ack";

    /** {@code payload.status} of the connection ack. */
    public static final String READINESS_STATUS_READY = "ready";

    /** {@code payload.readiness} reported while the runtime accepts requests. */
    public static final String READINESS_AGENT_READY = "AGENT_READY";

    /** Type marker of an event frame, as opposed to a response frame. */
    private static final String FRAME_TYPE_EVENT = "event";

    /** Key of the frame type. */
    private static final String KEY_TYPE = "type";

    /** Key of the event name. */
    private static final String KEY_EVENT = "event";

    /** Key of the event payload. */
    private static final String KEY_PAYLOAD = "payload";

    /** Key of the frame timestamp. */
    private static final String KEY_TIMESTAMP = "timestamp";

    /** Key of the readiness value inside the ack payload. */
    private static final String KEY_READINESS = "readiness";

    /** Key of the status value inside the ack payload. */
    private static final String KEY_STATUS = "status";

    private WireCodec() {
    }

    /**
     * Decode a WebSocket text frame into a request envelope.
     *
     * @param text frame payload
     * @return the envelope
     * @throws IllegalArgumentException when the text is not a JSON object usable as an envelope
     */
    public static E2AEnvelope decodeEnvelope(String text) {
        Map<String, Object> data = E2AJson.readMap(text);
        if (data == null) {
            throw new IllegalArgumentException("envelope is not a JSON object");
        }
        return E2AEnvelope.fromMap(data);
    }

    /**
     * Encode a response frame to JSON text.
     *
     * @param response frame to encode
     * @return JSON text
     */
    public static String encode(E2AResponse response) {
        return E2AJson.write(response.toMap());
    }

    /**
     * Encode the connection ack event frame. The gateway reads {@code payload.readiness} to decide whether
     * the runtime is ready.
     *
     * @return JSON text of the ack frame
     */
    public static String encodeConnectionAck() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(KEY_STATUS, READINESS_STATUS_READY);
        payload.put(KEY_READINESS, READINESS_AGENT_READY);
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put(KEY_TYPE, FRAME_TYPE_EVENT);
        ack.put(KEY_EVENT, CONNECTION_ACK_EVENT);
        ack.put(KEY_PAYLOAD, payload);
        ack.put(KEY_TIMESTAMP, System.currentTimeMillis() / 1000.0D);
        return E2AJson.write(ack);
    }
}
