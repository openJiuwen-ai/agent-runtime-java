/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.GatewayCronAutoConfiguration;
import com.openjiuwen.service.app.cron.AgentServiceCronExecutionClient;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Wires the enterprise cron module to the in-process Agent Service
 * orchestrator. Runs before {@link GatewayCronAutoConfiguration} so the local
 * fallback execution client is not created when an orchestrator is present.
 *
 * @since 0.1.5
 */
@AutoConfiguration(after = {AgentServiceAutoConfiguration.class, A2AAutoConfiguration.class,
        HostedRuntimeAutoConfiguration.class}, before = GatewayCronAutoConfiguration.class)
@ConditionalOnClass(name = "com.openjiuwen.runtime.cron.CronExecutionClient")
@ConditionalOnProperty(prefix = "openjiuwen.runtime.cron", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class AgentServiceCronAutoConfiguration {
    /**
     * Provides the in-process Agent Service execution adapter.
     *
     * @param orchestrator agent service orchestrator
     * @return cron execution client
     */
    @Bean
    @ConditionalOnBean(ServeOrchestrator.class)
    @ConditionalOnMissingBean(CronExecutionClient.class)
    public CronExecutionClient agentServiceCronExecutionClient(ServeOrchestrator orchestrator) {
        return new AgentServiceCronExecutionClient(orchestrator);
    }
}
