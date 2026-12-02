/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.hosted;

import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 托管模式：把三个 AgentHandler 注册到一个 HostedAgentDefinitions Bean。
 *
 * @since 2026-12-02
 */
@Configuration
class MyAgentConfig {
    @Bean
    AgentHandler workflowHandler() {
        return new MyAgentHandler("workflow");
    }

    @Bean
    AgentHandler dataHandler() {
        return new MyAgentHandler("data");
    }

    @Bean
    AgentHandler assistantHandler() {
        return new MyAgentHandler("assistant");
    }

    @Bean
    HostedAgentDefinitions hostedAgents(
        @Qualifier("workflowHandler") AgentHandler workflow,
        @Qualifier("dataHandler") AgentHandler data,
        @Qualifier("assistantHandler") AgentHandler assistant) {
        return HostedAgentDefinitions.builder()
            .add("workflow", workflow)
            .add("data", data)
            .add("assistant", assistant)
            .defaultAgent("assistant")
            .build();
    }
}
