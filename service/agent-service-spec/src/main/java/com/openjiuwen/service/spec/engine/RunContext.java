/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.Map;

/**
 * What a run of an agent is about, told in one place instead of through keys of the request.
 *
 * <p>The same values are also in the metadata of the request for agents that read them there:
 * {@code runtime.goalId}, {@code runtime.runId}, {@code runtime.trigger},
 * {@code runtime.inputKind}, {@code runtime.control} and {@code runtime.remoteToolResults}.
 *
 * @param goalId goal of the run; {@code null} when the agent works without goals
 * @param runId identifier of the run
 * @param trigger what started the run
 * @param inputKind why the run started
 * @param control the control the agent is asked to apply; {@code null} when the run is not a control
 * @param remoteResults results of remote calls keyed by tool call identifier; empty when the run
 *     delivers none
 * @since 0.1.6
 */
public record RunContext(String goalId, String runId, Trigger trigger, InputKind inputKind, ControlAction control,
        Map<String, String> remoteResults) {

    public RunContext {
        remoteResults = remoteResults == null ? Map.of() : Map.copyOf(remoteResults);
    }
}
