/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;

import java.nio.file.Path;
import java.util.List;

/**
 * Runs the agent once for a request that is no conversation. Nothing of the run is shown to the user or kept as a
 * session, and a tool call that would need an approval fails the run instead of waiting.
 *
 * @since 2026-12-28
 */
@FunctionalInterface
public interface SilentAgentRun {

    /**
     * Runs the agent and waits for its end.
     *
     * @param request the request that needs the run; its identity and model selection apply
     * @param task what the agent has to do
     * @return how the run ended
     */
    Outcome run(E2ARequestContext request, Task task);

    /**
     * One task.
     *
     * @param prompt the text of the user message
     * @param skills names of the skills the prompt refers to
     * @param directories directories outside the workspace the agent may read and write
     */
    record Task(String prompt, List<String> skills, List<Path> directories) {

        public Task {
            skills = List.copyOf(skills);
            directories = List.copyOf(directories);
        }
    }

    /**
     * The end of a run.
     *
     * @param error text of the first error, empty when the agent finished
     */
    record Outcome(String error) {

        /**
         * Tells whether the agent finished.
         *
         * @return true without an error
         */
        public boolean isSuccess() {
            return error.isEmpty();
        }
    }
}
