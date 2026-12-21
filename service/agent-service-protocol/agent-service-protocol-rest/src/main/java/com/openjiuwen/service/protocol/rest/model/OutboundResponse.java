/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A complete HTTP response, produced by the selected REST encoder.
 *
 * @param status HTTP status code
 * @param headers response headers
 * @param body encoded response body
 * @since 0.1.6
 */
public record OutboundResponse(int status, Map<String, String> headers, Object body) {

    public OutboundResponse {
        headers = headers == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(headers));
    }

    /** Creates a response with the given status and body. */
    public static OutboundResponse of(int status, Object body) {
        return new OutboundResponse(status, Map.of(), body);
    }
}
