/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a.client;

import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;

import org.a2aproject.sdk.spec.TaskState;

import java.util.Map;

/**
 * Structured terminal, input-required, or async-submitted result for a
 * coordinator-owned {@link RemoteAgentCaller#callOutcome} invocation.
 *
 * <p>When the deployment registers an {@link AsyncDelegationCapability} bean,
 * the async-capable caller may return a submitted/pending outcome
 * ({@code DELEGATION_PENDING}) after accepting trusted async delegation metadata;
 * subsequent facts arrive through the Runtime async sink rather than this
 * future. Synchronous callers keep the terminal or input-required contract.</p>
 *
 * @param remoteTaskId   the remote task id (may be {@code null} if never reported)
 * @param remoteState    terminal {@link TaskState} reported by the remote, or
 *                       submitted for an async pending outcome
 * @param resultCategory coarse category derived from {@code remoteState}
 *                       (e.g. {@code COMPLETED}, {@code INPUT_REQUIRED},
 *                       {@code REMOTE_BUSINESS_FAILURE}, {@code DELEGATION_PENDING})
 * @param result         the resolved business text; {@code null} when the
 *                       remote is in a non-final, input-required, or async
 *                       pending state
 * @param inputPrompt    the input-required prompt; non-{@code null} only when
 *                       {@code remoteState} is interrupted
 * @param remoteFailure  specific remote failure descriptor, when reported
 * @param responseMetadata independent metadata of a successful response, empty for legacy or non-success outcomes
 */
public record RemoteCallOutcome(String remoteTaskId, TaskState remoteState, String resultCategory, String result,
        String inputPrompt, AgentFailureDescriptor remoteFailure, Map<String, Object> responseMetadata) {
    /**
     * Canonical result category of a pending async delegation outcome: the remote accepted the
     * delegation and the parent waits for later facts through the Runtime async sink.
     */
    public static final String DELEGATION_PENDING_CATEGORY = "DELEGATION_PENDING";

    public RemoteCallOutcome(String remoteTaskId, TaskState remoteState, String resultCategory, String result,
            String inputPrompt, AgentFailureDescriptor remoteFailure) {
        this(remoteTaskId, remoteState, resultCategory, result, inputPrompt, remoteFailure, Map.of());
    }

    /**
     * Backward-compatible constructor for outcomes without a structured remote error.
     *
     * @param remoteTaskId remote task id
     * @param remoteState remote task state
     * @param resultCategory coarse result category
     * @param result business result text
     * @param inputPrompt input-required prompt
     */
    public RemoteCallOutcome(String remoteTaskId, TaskState remoteState, String resultCategory, String result,
            String inputPrompt) {
        this(remoteTaskId, remoteState, resultCategory, result, inputPrompt, null);
    }
}
