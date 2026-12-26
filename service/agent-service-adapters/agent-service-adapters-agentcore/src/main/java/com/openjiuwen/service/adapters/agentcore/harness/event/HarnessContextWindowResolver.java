/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import com.openjiuwen.core.context.context.ContextUtils;

/**
 * Resolves the context-window size of a model from the agent-core table.
 *
 * <p>The table {@code ContextUtils.MODEL_DEFAULT_CONTEXT_WINDOW_TOKENS} lives in agent-core, which the
 * AgentServer instance must not import. The instance asks this class instead (design section 3.3, F4 and
 * adapter split). The explicit per-deployment override the private repository read from
 * {@code react.context_engine_config.context_window_tokens} is not carried over: phase one always uses the
 * table, and a model missing from the table gets {@link #FALLBACK_TOKENS}.
 *
 * @since 2026-12-18
 */
public final class HarnessContextWindowResolver {

    /** Window used for a model the table does not know. */
    public static final int FALLBACK_TOKENS = 128_000;

    private HarnessContextWindowResolver() {
    }

    /**
     * Resolves the window of a model.
     *
     * @param modelName model name as sent to the provider
     * @return window size in tokens
     */
    public static int resolve(String modelName) {
        String key = modelName == null ? "" : modelName;
        Integer known = ContextUtils.MODEL_DEFAULT_CONTEXT_WINDOW_TOKENS.get(key);
        if (known != null && known > 0) {
            return known;
        }
        String trimmed = key.strip();
        if (!trimmed.equals(key)) {
            Integer retry = ContextUtils.MODEL_DEFAULT_CONTEXT_WINDOW_TOKENS.get(trimmed);
            if (retry != null && retry > 0) {
                return retry;
            }
        }
        return FALLBACK_TOKENS;
    }

    /**
     * Resolves the window of the active model, or the fallback when no model is given.
     *
     * @param modelName model name, may be blank
     * @return window size in tokens
     */
    public static int resolveDefault(String modelName) {
        return resolve(modelName);
    }
}
