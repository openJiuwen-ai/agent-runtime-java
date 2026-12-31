/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Result of a call to a remote capability.
 *
 * @param operationId identifier the runtime assigned to the operation
 * @param outcome outcome of the operation
 * @param result result payload of the operation; {@code null} when there is none yet
 * @param question question the remote capability asks the user; {@code null} when none
 * @param responseMetadata structured response fields of a completed call, separate from the result payload
 * @since 0.1.6
 */
public record RemoteResult(String operationId, RemoteOutcome outcome, Object result, Object question,
        Map<String, Object> responseMetadata) {

    /**
     * Creates a result without response metadata, as supplied by existing invokers.
     *
     * @param operationId identifier of the remote operation
     * @param outcome reported outcome
     * @param result result returned by the remote operation
     * @param question question awaiting an answer
     */
    public RemoteResult(String operationId, RemoteOutcome outcome, Object result, Object question) {
        this(operationId, outcome, result, question, Map.of());
    }

    public RemoteResult {
        if (operationId == null || operationId.isBlank()) {
            throw new IllegalArgumentException("operationId is required");
        }
        if (outcome == null) {
            throw new IllegalArgumentException("outcome is required");
        }
        responseMetadata = outcome == RemoteOutcome.COMPLETED && responseMetadata != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(responseMetadata)) : Map.of();
    }
}
