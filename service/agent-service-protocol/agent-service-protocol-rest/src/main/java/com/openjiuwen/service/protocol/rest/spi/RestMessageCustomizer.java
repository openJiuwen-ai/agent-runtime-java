/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.spi;

import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.InboundRequest;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * Optional, thread-safe customization of REST message bodies, independent of HTTP and SSE framing.
 *
 * @since 0.1.6
 */
public interface RestMessageCustomizer {
    /**
     * Return the body to decode and authorize. Only selected bodyFields reach the agent as metadata.body.
     */
    default ObjectNode onRequest(InboundRequest request, ObjectNode body, Map<String, String> bodyFields) {
        return body;
    }

    /**
     * Return one JSON body for this delivery. The object is private to this response or SSE event.
     */
    default ObjectNode onResponse(DisplayContext context, ObjectNode body) {
        return body;
    }
}
