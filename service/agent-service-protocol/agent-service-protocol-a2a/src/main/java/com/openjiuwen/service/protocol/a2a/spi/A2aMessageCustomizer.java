/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.spi;

import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;

/**
 * Optional, thread-safe customization of SDK messages for the engine A2A endpoint.
 *
 * @since 0.1.6
 */
public interface A2aMessageCustomizer {
    /**
     * Called once per send before the effective task is authorized and mapped.
     *
     * @param agentId identifier of the addressed agent
     * @param caller authenticated caller
     * @param request SDK message parameters before decoding
     * @return message parameters to pass to the A2A adapter
     */
    default MessageSendParams onRequest(String agentId, TrustedSubject caller, MessageSendParams request) {
        return request;
    }

    /**
     * Return a compatible SDK object for this delivery. The supplied copy is isolated from the task store.
     *
     * @param agentId identifier of the addressed agent
     * @param caller authenticated caller
     * @param response isolated SDK object for this delivery
     * @return SDK object to encode for this delivery
     */
    default StreamingEventKind onResponse(String agentId, TrustedSubject caller, StreamingEventKind response) {
        return response;
    }
}
