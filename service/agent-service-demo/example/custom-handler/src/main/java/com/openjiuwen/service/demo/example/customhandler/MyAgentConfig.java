/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.customhandler;

import com.openjiuwen.service.spec.spi.AgentHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 单实例模式：注册一个 AgentHandler Bean。
 *
 * @since 2026-12-02
 */
@Configuration
class MyAgentConfig {
    @Bean
    AgentHandler agentHandler() {
        return new MyAgentHandler("my-agent");
    }
}
