/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.engine.A2aRemoteInvoker;
import com.openjiuwen.service.app.engine.EngineProperties;
import com.openjiuwen.service.app.engine.GoalAgentRegistry;
import com.openjiuwen.service.app.engine.RestSubjectResolver;
import com.openjiuwen.service.engine.DefaultRuntimeEngine;
import com.openjiuwen.service.protocol.customrest.CustomRestProtocolAdapter;
import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.engine.ProtocolAdapter;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.goal.GoalService;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Wires the runtime engine and the goal context management.
 *
 * <p>Applications register their agents on the {@link GoalAgentRegistry} bean: how the inputs of
 * an agent are placed, and how a handler that runs is obtained. The engine takes a new handler
 * for every goal and lets go of it when the goal closes; what a goal remembers lives in the
 * context of the goal. A remote invoker is
 * optional. Goal contexts are kept in memory; a store that keeps them elsewhere can be plugged in
 * through {@link GoalService}.
 *
 * @since 0.1.6
 */
@AutoConfiguration
@ConditionalOnProperty(name = "openjiuwen.service.engine.enabled", havingValue = "true", matchIfMissing = true)
@org.springframework.boot.context.properties.EnableConfigurationProperties(EngineProperties.class)
public class RuntimeEngineAutoConfiguration {

    private static final int DEFAULT_MAX_CONCURRENT_RUNS = 64;

    @Bean
    @ConditionalOnMissingBean
    RestSubjectResolver restSubjectResolver() {
        return RestSubjectResolver::fromGatewayHeaders;
    }

    @Bean
    @ConditionalOnMissingBean
    GoalAgentRegistry goalAgentRegistry() {
        return new GoalAgentRegistry();
    }

    /**
     * Creates the goal service. The contexts live in memory; nothing survives a restart.
     *
     * @return the goal service
     */
    @Bean
    @ConditionalOnMissingBean
    GoalService goalService() {
        return new InMemoryGoalService();
    }

    /**
     * Creates the protocol adapter of Custom REST. An application that registers a
     * {@link ProtocolAdapter} of its own replaces it, and the entry point uses that one.
     *
     * @return the adapter
     */
    @Bean
    @ConditionalOnMissingBean(ProtocolAdapter.class)
    CustomRestProtocolAdapter engineCustomRestProtocolAdapter() {
        return new CustomRestProtocolAdapter();
    }

    /**
     * Calls remote capabilities that are A2A agents, through the A2A client of the runtime.
     *
     * <p>An application that calls remote capabilities through another protocol provides its own
     * {@link RemoteInvoker}.
     *
     * @param caller the A2A client of the runtime
     * @param properties settings of the engine
     * @return the invoker
     */
    @Bean
    @ConditionalOnMissingBean(RemoteInvoker.class)
    @ConditionalOnProperty(name = "openjiuwen.service.engine.enabled", havingValue = "true", matchIfMissing = true)
    A2aRemoteInvoker a2aRemoteInvoker(ObjectProvider<RemoteAgentCaller> caller, EngineProperties properties,
            ObjectProvider<com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry> remoteAgents) {
        RemoteAgentCaller client = caller.getIfAvailable();
        if (client == null) {
            return null;
        }
        return new A2aRemoteInvoker(client, properties.getRemoteCallbackUrl(), remoteAgents.getIfAvailable());
    }

    /**
     * Creates the runtime engine.
     *
     * @param agents the registered agents
     * @param goalService manages the contexts of goals
     * @param remoteInvoker calls remote capabilities, when the application provides one
     * @param properties settings of the engine
     * @return the engine
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(RuntimeEngine.class)
    RuntimeEngine runtimeEngine(GoalAgentRegistry agents, GoalService goalService,
            ObjectProvider<RemoteInvoker> remoteInvoker, EngineProperties properties) {
        RemoteInvoker invoker = remoteInvoker.getIfAvailable();
        return new DefaultRuntimeEngine(agents::resolve, invoker, goalService, DEFAULT_MAX_CONCURRENT_RUNS,
                java.time.Clock.systemUTC(), Math.max(1, properties.getMaxConcurrentGoalsPerSession()));
    }
}
