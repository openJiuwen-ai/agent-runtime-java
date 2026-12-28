/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.dispatch.E2ADispatchConfiguration;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.ingress.E2AExecutors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Registers the HTTP ingress of the enterprise edition.
 *
 * <p>Active for a servlet web application that has a dispatcher, which is the case when the application supplies
 * a request handler. The dispatcher and its frame writer come from the dispatch configuration and are shared
 * with the WebSocket ingress.
 *
 * @since 2026-12-18
 */
@AutoConfiguration
@AutoConfigureAfter(E2ADispatchConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(E2ADispatcher.class)
public class E2AHttpConfiguration {
    private static final Logger log = LoggerFactory.getLogger(E2AHttpConfiguration.class);

    /** Threads that run streamed HTTP dispatch bodies off the servlet thread. */
    public static final int HTTP_DISPATCH_POOL_SIZE = 4;

    /**
     * Create the configuration.
     */
    public E2AHttpConfiguration() {
        log.info("E2A HTTP ingress registered at prefix={}", E2AHttpController.PREFIX);
    }

    /**
     * Create the scheduler that times keepalive comments of streamed answers. One thread serves every open
     * stream; each stream holds one timer.
     *
     * @return the scheduler
     */
    @Bean(destroyMethod = "shutdown")
    public ScheduledExecutorService e2aKeepaliveScheduler() {
        return E2AExecutors.scheduler("e2a-keepalive-");
    }

    /**
     * Create the pool that runs streamed HTTP dispatch bodies. It is separate from the WebSocket dispatch pool
     * so that neither ingress can starve the other.
     *
     * @return the pool
     */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService e2aHttpDispatchExecutor() {
        return E2AExecutors.fixedPool("e2a-http-dispatch-", HTTP_DISPATCH_POOL_SIZE);
    }

    /**
     * Create the controller.
     *
     * @param dispatcher the shared dispatcher
     * @param keepaliveScheduler scheduler for keepalive comments
     * @param dispatchExecutor pool that runs streamed dispatch bodies
     * @return the controller
     */
    @Bean
    public E2AHttpController e2aHttpController(E2ADispatcher dispatcher,
            @Qualifier("e2aKeepaliveScheduler") ScheduledExecutorService keepaliveScheduler,
            @Qualifier("e2aHttpDispatchExecutor") ExecutorService dispatchExecutor) {
        return new E2AHttpController(dispatcher, keepaliveScheduler, dispatchExecutor);
    }

    /**
     * Create the controller of the skill and MCP paths.
     *
     * @param dispatcher the shared dispatcher
     * @return the controller
     */
    @Bean
    public E2AExtensionHttpController e2aExtensionHttpController(E2ADispatcher dispatcher) {
        return new E2AExtensionHttpController(dispatcher);
    }

    /**
     * Create the advice that answers unmapped paths under the gateway prefix. It is a bean of this
     * configuration, not a class picked up by component scanning, so an application without a dispatcher never
     * gets it and its 404 answers stay what the framework makes of them.
     *
     * @return the advice
     */
    @Bean
    public E2AHttpUnknownPathAdvice e2aHttpUnknownPathAdvice() {
        return new E2AHttpUnknownPathAdvice();
    }
}
