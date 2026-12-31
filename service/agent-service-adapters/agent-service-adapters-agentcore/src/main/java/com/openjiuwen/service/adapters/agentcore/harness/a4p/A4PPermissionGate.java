/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.util.Map;

/**
 * A4P gate consulted by the permission rail when a tool call would otherwise ask the user.
 *
 * @since 2026-12-30
 */
@FunctionalInterface
public interface A4PPermissionGate {
    /**
     * Decides one tool call.
     *
     * @param sessionId session id of the call
     * @param toolName tool name
     * @param params tool arguments
     * @return decision
     */
    Decision decide(String sessionId, String toolName, Map<String, Object> params);

    /**
     * Outcome of the gate.
     */
    enum Outcome {
        /** Let the call run without asking the user. */
        APPROVE,
        /** Refuse the call with the given code and feedback. */
        REJECT,
        /** Let the normal interactive approval flow handle the call. */
        PASS_THROUGH
    }

    /**
     * Gate decision.
     *
     * @param outcome outcome
     * @param code error code for a rejection
     * @param feedback rejection feedback
     */
    record Decision(Outcome outcome, String code, String feedback) {
        /**
         * Approve decision.
         *
         * @return approve decision
         */
        public static Decision approve() {
            return new Decision(Outcome.APPROVE, "", "");
        }

        /**
         * Reject decision.
         *
         * @param code error code
         * @param feedback feedback text
         * @return reject decision
         */
        public static Decision reject(String code, String feedback) {
            return new Decision(Outcome.REJECT, code == null ? "" : code, feedback == null ? "" : feedback);
        }

        /**
         * Pass-through decision.
         *
         * @return pass-through decision
         */
        public static Decision passThrough() {
            return new Decision(Outcome.PASS_THROUGH, "", "");
        }
    }
}
