/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Outcome of one cron execution.
 *
 * @param finalText final assistant text when available
 * @param isFailed true when execution failed
 * @param isAwaitingApproval true when paused for approval
 * @param status execution status ({@code succeeded}/{@code skipped}/{@code failed}/{@code awaiting_approval})
 * @since 0.1.5
 */
public record CronExecutionResult(String finalText, boolean isFailed, boolean isAwaitingApproval, String status) {
    /**
     * Normalizes missing status from legacy flags.
     *
     * @param finalText final text
     * @param isFailed failed flag
     * @param isAwaitingApproval approval flag
     * @param status optional explicit status
     */
    public CronExecutionResult {
        if (status == null || status.isBlank()) {
            status = isAwaitingApproval ? "awaiting_approval" : isFailed ? "failed" : "succeeded";
        }
    }

    /**
     * Returns whether execution failed.
     *
     * @return true when execution failed
     */
    public boolean failed() {
        return isFailed;
    }

    /**
     * Returns whether execution is paused for approval.
     *
     * @return true when paused for approval
     */
    public boolean awaitingApproval() {
        return isAwaitingApproval;
    }

    /**
     * Backward-compatible constructor deriving status from flags.
     *
     * @param finalText final text
     * @param isFailed failed flag
     * @param isAwaitingApproval approval flag
     */
    public CronExecutionResult(String finalText, boolean isFailed, boolean isAwaitingApproval) {
        this(finalText, isFailed, isAwaitingApproval, null);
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
