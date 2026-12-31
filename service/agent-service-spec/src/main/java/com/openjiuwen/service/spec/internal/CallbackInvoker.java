/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.internal;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Synchronous boundary for host callbacks and providers with no common failure type.
 * Each caller decides whether to recover, notify observers, or propagate the original failure.
 *
 * @since 0.1.6
 */
public final class CallbackInvoker {
    private CallbackInvoker() {
    }

    /**
     * Invoke once on the calling thread. Errors and failures of the handler propagate unchanged.
     *
     * @param <T> result type
     * @param callback operation provided by the host or adapter
     * @param onFailure policy for unchecked callback failures
     * @return the result or the fallback selected by the caller
     */
    public static <T> T call(Supplier<T> callback, Function<RuntimeException, T> onFailure) {
        // The task never escapes. run() completes before get(), even on an interrupted caller.
        FutureTask<T> task = new FutureTask<>(callback::get);
        task.run();
        try {
            return task.get();
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException failure) {
                return onFailure.apply(failure);
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException("Unexpected wait for a completed callback", interrupted);
        }
    }

    /**
     * Invoke a callback that does not return a value.
     *
     * @param callback operation to invoke
     * @param onFailure handler for unchecked callback failures
     */
    public static void run(Runnable callback, Consumer<RuntimeException> onFailure) {
        call(() -> {
            callback.run();
            return true;
        }, failure -> {
            onFailure.accept(failure);
            return false;
        });
    }
}
