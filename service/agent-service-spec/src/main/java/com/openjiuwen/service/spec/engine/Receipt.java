/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Acknowledgement of an input or a command.
 *
 * <p>Acceptance means the runtime has taken the input in. It does not mean the input was executed
 * or succeeded.
 *
 * @param messageId identifier of the acknowledged message or command
 * @param goalId goal the input was given to; {@code null} when the input has no goal or was
 *     rejected
 * @param runId run the input was given to when it has no goal; {@code null} otherwise
 * @param status acceptance status
 * @param reason reason of a rejection; {@code null} when accepted
 * @since 0.1.6
 */
public record Receipt(String messageId, String goalId, String runId, ReceiptStatus status, String reason) {

    public Receipt {
        if (status == null) {
            throw new IllegalArgumentException("status is required");
        }
    }

    /**
     * An acceptance for a goal.
     */
    public static Receipt forGoal(String messageId, String goalId) {
        return new Receipt(messageId, goalId, null, ReceiptStatus.ACCEPTED, null);
    }

    /**
     * An acceptance for a run that has no goal.
     */
    public static Receipt forRun(String messageId, String runId) {
        return new Receipt(messageId, null, runId, ReceiptStatus.ACCEPTED, null);
    }

    /**
     * A rejection with a reason.
     */
    public static Receipt rejected(String messageId, String reason) {
        return new Receipt(messageId, null, null, ReceiptStatus.REJECTED, reason);
    }
}
