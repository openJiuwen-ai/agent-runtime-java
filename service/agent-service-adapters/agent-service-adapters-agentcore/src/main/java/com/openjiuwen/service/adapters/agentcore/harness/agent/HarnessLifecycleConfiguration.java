/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides the process owner of the Core Runner as a bean, so that an embedding application can obtain it
 * without naming the adapter's middleware and external-service types.
 *
 * <p>The class is imported explicitly by the embedding application rather than registered as an
 * auto-configuration: only an application that builds agents through the harness needs the Runner.
 *
 * @since 2026-12-19
 */
@Configuration(proxyBeanMethods = false)
public class HarnessLifecycleConfiguration {

    /**
     * Creates the process owner of the Runner from the registrars the adapter's auto-configurations provide.
     *
     * <p>The middleware registrar is optional: an application without the middleware adapter on its class
     * path starts the Runner with the default configuration. When present, the owner applies it right
     * before {@code Runner.start()}, the same way it registers the external services.
     *
     * @param middleware process middleware registration, absent when the application has none
     * @param registrar process external-service registration
     * @return the lifecycle, closed when the context shuts down
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(PooledCoreRunnerLifecycle.class)
    public PooledCoreRunnerLifecycle pooledCoreRunnerLifecycle(
            @Autowired(required = false) MiddlewareAdapterRegistrar middleware, ExternalSvcAdapterRegistrar registrar) {
        return new PooledCoreRunnerLifecycle(middleware, registrar);
    }
}
