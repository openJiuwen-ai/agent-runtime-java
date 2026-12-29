/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/core/user_console/user_face_upstream.py ({@code UserFaceUpstreams}).
 *
 * <p>Gateway upstream origins the user plane should reverse-proxy to (frozen dataclass).
 *
 * @param gatewayHttp HTTP gateway origin
 * @param gatewayWs WebSocket gateway origin (as an http(s) origin)
 * @since 2026-12-18
 */
public record UserFaceUpstreams(String gatewayHttp, String gatewayWs) {
    /**
     * Response headers consumed by nginx {@code auth_request_set}.
     *
     * @return {@code X-Gateway-Http-Upstream} and {@code X-Gateway-Ws-Upstream}
     */
    public Map<String, String> asHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(UserFaceUpstream.HDR_GATEWAY_HTTP, gatewayHttp);
        headers.put(UserFaceUpstream.HDR_GATEWAY_WS, gatewayWs);
        return headers;
    }
}
