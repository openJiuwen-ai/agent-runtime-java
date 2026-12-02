/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.corehandler;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.spec.lifecycle.AgentInitHook;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.Map;

/**
 * 默认 Core Handler 的 Agent Service 启动类：在 Init 阶段把一个 ReActAgent 注册到 Core ResourceMgr，
 * {@code openjiuwen.service.agent-id} 指向这个 Agent。
 * <p>
 * 模型配置从环境变量读取：{@code OPENJIUWEN_API_BASE}、{@code OPENJIUWEN_API_KEY}、{@code OPENJIUWEN_MODEL_NAME}。
 * </p>
 *
 * @since 2026-12-02
 */
@SpringBootApplication
public class MyAgentApplication {

    private static final String PROVIDER = "OpenAI";

    private static final String SYSTEM_PROMPT = "You are a helpful assistant. Answer concisely and accurately.";

    private static final int MAX_ITERATIONS = 5;

    private static final int CONTEXT_WINDOW_LIMIT = 10;

    public static void main(String[] args) {
        SpringApplication.run(MyAgentApplication.class, args);
    }

    @Bean
    AgentInitHook registerAgent(@Value("${openjiuwen.service.agent-id}") String agentId) {
        return context -> Runner.resourceMgr()
            .addAgent(AgentCard.builder().id(agentId).name(agentId).build(), () -> createAgent(agentId));
    }

    private static ReActAgent createAgent(String agentId) {
        ReActAgentConfig agentConfig = ReActAgentConfig.builder()
            .promptTemplate(List.of(Map.of("role", "system", "content", SYSTEM_PROMPT)))
            .maxIterations(MAX_ITERATIONS)
            .build()
            .configureModelClient(PROVIDER, requireEnv("OPENJIUWEN_API_KEY"), requireEnv("OPENJIUWEN_API_BASE"),
                requireEnv("OPENJIUWEN_MODEL_NAME"), true)
            .configureContextEngine(null, CONTEXT_WINDOW_LIMIT, false);
        ReActAgent agent = new ReActAgent(AgentCard.builder().id(agentId).name(agentId).build());
        agent.configure(agentConfig);
        return agent;
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Environment variable " + name + " is required");
        }
        return value;
    }
}
