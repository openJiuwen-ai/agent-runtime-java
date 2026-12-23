/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

import com.openjiuwen.service.spec.engine.TrustedSubject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An HTTP request handed to the selected REST decoder.
 *
 * <p>The network layer reads the request, resolves the agent and the caller's identity, and gives
 * the decoder this object. The decoder never touches the servlet or reactive APIs.
 *
 * @param method HTTP method
 * @param path request path
 * @param headers request headers
 * @param pathParams parameters extracted from the path by the route
 * @param queryParams query parameters
 * @param body raw request body
 * @param agentId agent resolved from the route
 * @param subject verified identity of the caller
 * @since 0.1.6
 */
public record InboundRequest(String method, String path, Map<String, List<String>> headers,
        Map<String, String> pathParams, Map<String, List<String>> queryParams, byte[] body, String agentId,
        TrustedSubject subject) {

    public InboundRequest {
        headers = copy(headers);
        pathParams = pathParams == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(pathParams));
        queryParams = copy(queryParams);
        body = body == null ? new byte[0] : body.clone();
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId is required");
        }
        if (subject == null) {
            throw new IllegalArgumentException("subject is required");
        }
    }

    @Override
    public byte[] body() {
        return body.clone();
    }

    private static Map<String, List<String>> copy(Map<String, List<String>> source) {
        if (source == null) {
            return Map.of();
        }
        Map<String, List<String>> copy = new LinkedHashMap<>();
        source.forEach((key, values) -> copy.put(key, List.copyOf(new ArrayList<>(values))));
        return Map.copyOf(copy);
    }
}
