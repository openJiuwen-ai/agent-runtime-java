/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.heartbeat;

import com.openjiuwen.service.adapters.agentcore.harness.heartbeat.HarnessHeartbeatBackend;
import com.openjiuwen.service.heartbeat.HeartbeatAutoConfiguration;
import com.openjiuwen.service.heartbeat.HeartbeatJobService;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Wires the agent's heartbeat tools to the heartbeat job service of this AgentServer.
 *
 * <p>Only takes effect when the heartbeat module is enabled: {@code HeartbeatAutoConfiguration}
 * registers {@link HeartbeatJobService} under {@code openjiuwen.service.heartbeat.enabled},
 * and without that bean no backend is created, so the agent gets no heartbeat tools. This
 * mirrors Python, where {@code HeartbeatRuntimeBridge.build_tools} returns an empty list
 * when no service is attached.</p>
 *
 * @since 2026-12-31
 */
@AutoConfiguration(after = HeartbeatAutoConfiguration.class)
public class AgentServerHeartbeatAutoConfiguration {

    /**
     * Provides the backend behind the agent's heartbeat tools.
     *
     * @param service heartbeat job service of this AgentServer
     * @return heartbeat tool backend
     */
    @Bean
    @ConditionalOnBean(HeartbeatJobService.class)
    @ConditionalOnMissingBean(HarnessHeartbeatBackend.class)
    public HarnessHeartbeatBackend agentServerHeartbeatToolBackend(HeartbeatJobService service) {
        return new AgentServerHeartbeatToolBackend(service);
    }
}
