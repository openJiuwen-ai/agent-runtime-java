/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

import com.openjiuwen.service.spec.engine.TrustedSubject;

/** POST body and trusted route context. Headers and query parameters stay with the host. */
public record InboundRequest(byte[] body, String agentId, TrustedSubject subject) {

    public InboundRequest {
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
}
