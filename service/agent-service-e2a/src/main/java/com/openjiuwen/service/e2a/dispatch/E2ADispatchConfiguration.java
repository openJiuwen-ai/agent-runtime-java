/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.ingress.E2AExecutors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.ExecutorService;

/**
 * Creates the dispatcher and the frame writer shared by both ingresses.
 *
 * <p>Active when the application supplies an {@link E2ARequestHandler}. The WebSocket and HTTP configurations
 * depend on these beans and never create their own, so a runtime with both transports still has one dispatcher
 * and one in-flight registry.
 *
 * @since 2026-12-18
 */
@AutoConfiguration
@ConditionalOnBean(E2ARequestHandler.class)
public class E2ADispatchConfiguration {

    /** Threads that write streamed frames. */
    public static final int SENDER_POOL_SIZE = 4;

    /** Threads that run slow calls. More than the dispatch pool has, because one call can take minutes. */
    static final int SLOW_CALL_POOL_SIZE = 8;

    /** Slow calls that may wait for a thread; a longer queue would only outlast the caller's patience. */
    static final int SLOW_CALL_QUEUE_CAPACITY = 32;

    /**
     * Create the dispatcher.
     *
     * @param requestHandler the handler of the eight RPCs
     * @param e2aSenderExecutor pool that writes streamed frames
     * @param e2aSlowCallExecutor pool that runs slow calls
     * @return the dispatcher
     */
    @Bean(destroyMethod = "shutdown")
    public E2ADispatcher e2aDispatcher(E2ARequestHandler requestHandler,
            @Qualifier("e2aSenderExecutor") ExecutorService e2aSenderExecutor,
            @Qualifier("e2aSlowCallExecutor") ExecutorService e2aSlowCallExecutor) {
        return new E2ADispatcher(requestHandler, e2aSenderExecutor, e2aSlowCallExecutor);
    }

    /**
     * Create the pool that writes streamed frames.
     *
     * @return the pool
     */
    @Bean(name = "e2aSenderExecutor", destroyMethod = "shutdown")
    public ExecutorService e2aSenderExecutor() {
        return E2AExecutors.fixedPool("e2a-sender-", SENDER_POOL_SIZE);
    }

    /**
     * Create the pool that runs slow calls, so they never occupy the threads that serve chat and cancellation.
     *
     * @return the pool
     */
    @Bean(name = "e2aSlowCallExecutor", destroyMethod = "shutdown")
    public ExecutorService e2aSlowCallExecutor() {
        return E2AExecutors.fixedPool("e2a-slow-", SLOW_CALL_POOL_SIZE, SLOW_CALL_QUEUE_CAPACITY);
    }
}
