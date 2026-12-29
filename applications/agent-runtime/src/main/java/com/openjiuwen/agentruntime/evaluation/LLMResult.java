/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import java.util.Objects;

/**
 * Port of agent_runtime/evaluation/llm.py (LLMResult).
 *
 * <p>Result of one LLM call (never thrown; the {@code error} field records the failure).
 *
 * @param status ok | error
 * @param text raw model output (empty on error)
 * @param latencyMs call latency in milliseconds
 * @param error error description (empty on success)
 * @since 2026-12-18
 */
public record LLMResult(String status, String text, double latencyMs, String error) {

    /**
     * Canonical constructor; null strings become empty (the Python dataclass defaults).
     *
     * @param status ok | error
     * @param text raw model output
     * @param latencyMs latency in milliseconds
     * @param error error description
     */
    public LLMResult {
        Objects.requireNonNull(status, "status");
        text = text == null ? "" : text;
        error = error == null ? "" : error;
    }

    /**
     * Successful result.
     *
     * @param text model output
     * @param latencyMs latency in milliseconds
     * @return the result
     */
    public static LLMResult ok(String text, double latencyMs) {
        return new LLMResult("ok", text, latencyMs, "");
    }

    /**
     * Failed result.
     *
     * @param error error description
     * @param latencyMs latency in milliseconds
     * @return the result
     */
    public static LLMResult error(String error, double latencyMs) {
        return new LLMResult("error", "", latencyMs, error);
    }
}
