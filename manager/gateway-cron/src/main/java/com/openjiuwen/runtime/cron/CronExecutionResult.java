/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Outcome of one cron execution.
 *
 * @param finalText final assistant text when available
 * @param failed true when execution failed
 * @param awaitingApproval true when paused for approval
 * @param status execution status ({@code succeeded}/{@code skipped}/{@code failed}/{@code awaiting_approval})
 * @since 0.1.5
 */
public record CronExecutionResult(String finalText, boolean failed, boolean awaitingApproval, String status) {
    /**
     * Normalizes missing status from legacy flags.
     *
     * @param finalText final text
     * @param failed failed flag
     * @param awaitingApproval approval flag
     * @param status optional explicit status
     */
    public CronExecutionResult {
        if (status == null || status.isBlank()) {
            status = awaitingApproval ? "awaiting_approval" : failed ? "failed" : "succeeded";
        }
    }

    /**
     * Backward-compatible constructor deriving status from flags.
     *
     * @param finalText final text
     * @param failed failed flag
     * @param awaitingApproval approval flag
     */
    public CronExecutionResult(String finalText, boolean failed, boolean awaitingApproval) {
        this(finalText, failed, awaitingApproval, null);
    }

    /**
     * Creates a skipped result (e.g. proactive tick with no recommendation).
     *
     * @param finalText user-visible notice
     * @return skipped result
     */
    public static CronExecutionResult skipped(String finalText) {
        return new CronExecutionResult(finalText, false, false, "skipped");
    }

    /**
     * Creates a successful result.
     *
     * @param finalText final text
     * @return result
     */
    public static CronExecutionResult success(String finalText) {
        return new CronExecutionResult(finalText, false, false);
    }

    /**
     * Creates a failed result.
     *
     * @return result
     */
    public static CronExecutionResult failure() {
        return new CronExecutionResult(null, true, false);
    }

    /**
     * Creates a failed result with message.
     *
     * @param finalText failure text
     * @return failed result
     */
    public static CronExecutionResult failed(String finalText) {
        return new CronExecutionResult(finalText, true, false, "failed");
    }
}
