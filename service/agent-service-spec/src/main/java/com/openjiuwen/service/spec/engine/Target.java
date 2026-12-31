/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * The object an input or a command is explicitly addressed to.
 *
 * <p>All fields are optional. An empty target means the input is not addressed; the runtime then
 * asks the agent whether it starts a new goal or belongs to an existing one.
 *
 * @param goalId goal identifier
 * @param runId run identifier, for a run that has no goal
 * @param interactionId identifier of the interaction the input answers
 * @param operationId identifier of the remote operation the input delivers a result for
 * @since 0.1.6
 */
public record Target(String goalId, String runId, String interactionId, String operationId) {

    private static final Target NONE = new Target(null, null, null, null);

    /**
     * An empty target.
     *
     * @return target without an explicit destination
     */
    public static Target none() {
        return NONE;
    }

    /**
     * A target that addresses a goal.
     *
     * @param goalId identifier of the goal
     * @return target identifying only the goal
     */
    public static Target goal(String goalId) {
        return new Target(goalId, null, null, null);
    }

    /**
     * A target that addresses a run that has no goal.
     *
     * @param runId identifier of the standalone run
     * @return target identifying only the run
     */
    public static Target run(String runId) {
        return new Target(null, runId, null, null);
    }

    /**
     * Whether no field is set.
     *
     * @return {@code true} when no identifier is set
     */
    public boolean isEmpty() {
        return goalId == null && runId == null && interactionId == null && operationId == null;
    }
}
