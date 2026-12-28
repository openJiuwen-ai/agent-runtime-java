/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.function.Consumer;

/**
 * Thread-local progress callback for long-running agent tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tool_progress_context}.
 * The Python implementation uses {@code contextvars.ContextVar}; the Java equivalent
 * is a {@link ThreadLocal} so the callback is scoped to the current thread (and,
 * under virtual threads, to the current virtual thread).
 *
 * <p>A "token" in Python's {@code ContextVar} sense becomes a no-op reset handle
 * here; callers that previously held the token simply call {@link #resetToolProgress()}.
 *
 * @since 2026-12-21
 */
public final class ToolProgressContext {
    private static final Logger LOG = LoggerFactory.getLogger(ToolProgressContext.class);

    private static final ThreadLocal<ToolProgressCallback> CURRENT_TOOL_PROGRESS = new ThreadLocal<>();

    private ToolProgressContext() {
    }

    /**
     * Functional interface mirroring Python's
     * {@code Callable[[dict[str, Any]], Awaitable[None]]}.
     *
     * <p>Java rail callbacks are synchronous, so the callback accepts a {@link Map}
     * and returns {@code void}.
     */
    @FunctionalInterface
    public interface ToolProgressCallback {
        /**
         * Reports one progress event of the running tool.
         *
         * @param event the progress event, with the fields the tool chooses to report
         */
        void onProgress(Map<String, Object> event);
    }

    /**
     * Bind a tool-progress callback to the current thread.
     *
     * @param callback the callback to install (may be {@code null} to clear)
     * @return a reset handle that restores the previous callback when invoked
     */
    public static Consumer<Void> bindToolProgress(ToolProgressCallback callback) {
        ToolProgressCallback previous = CURRENT_TOOL_PROGRESS.get();
        CURRENT_TOOL_PROGRESS.set(callback);
        return v -> {
            if (previous != null) {
                CURRENT_TOOL_PROGRESS.set(previous);
            } else {
                CURRENT_TOOL_PROGRESS.remove();
            }
        };
    }

    /**
     * Return the currently bound tool-progress callback, or {@code null}.
     *
     * @return the current callback or {@code null}
     */
    public static ToolProgressCallback currentToolProgress() {
        return CURRENT_TOOL_PROGRESS.get();
    }

    /**
     * Reset the tool-progress callback.
     *
     * @param resetHandle the handle returned by {@link #bindToolProgress(ToolProgressCallback)};
     *                    may be {@code null}
     */
    public static void resetToolProgress(Runnable resetHandle) {
        if (resetHandle != null) {
            resetHandle.run();
        }
    }
}
