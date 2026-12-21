/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.output;

import com.openjiuwen.service.spec.engine.EventType;

import java.util.concurrent.CompletionStage;

/**
 * Public display output bound to a single agent call. Safe to pass explicitly to a worker.
 *
 * @since 0.1.6
 */
@FunctionalInterface
public interface OutputPublisher {
    /**
     * Publishes display content only. Never include credentials, internal tool data or control fields.
     *
     * @param type MESSAGE, PROGRESS or an approved CUSTOM notice
     * @param publicPayload public text or a registered display payload
     * @return local admission outcome, independent of client delivery
     */
    CompletionStage<PublishReceipt> publish(EventType type, Object publicPayload);
}
