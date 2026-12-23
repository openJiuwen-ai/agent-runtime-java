/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

/**
 * One frame of a streaming response, produced by a protocol adapter.
 *
 * @param eventName name of the frame, for example the SSE event name; may be {@code null}
 * @param data encoded frame content, ready to be written to the connection
 * @since 0.1.6
 */
public record OutboundFrame(String eventName, Object data) {

    /** A frame without an event name. */
    public static OutboundFrame of(Object data) {
        return new OutboundFrame(null, data);
    }
}
