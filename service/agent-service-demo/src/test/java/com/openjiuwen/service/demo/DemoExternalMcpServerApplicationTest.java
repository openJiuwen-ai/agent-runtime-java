/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

/**
 * Tests demo MCP profile behavior against a local streamable HTTP MCP server
 * built on the official SDK.
 *
 * @since 2026-06-24
 */
@SpringBootTest(properties = {"openjiuwen.service.llm.provider=OpenAI",
        "openjiuwen.service.llm.api-key=test-key", "openjiuwen.service.llm.api-base=http://localhost:8999",
        "openjiuwen.service.llm.model-name=test-model", "openjiuwen.service.llm.auto-discover=false"})
@ActiveProfiles("mcp")
class DemoExternalMcpServerApplicationTest {
    private static final SdkStreamableMcpTestServer MCP_SERVER = SdkStreamableMcpTestServer.start();

    @Autowired
    private AgentHandler agentHandler;

    @DynamicPropertySource
    static void configureExternalMcpServer(DynamicPropertyRegistry registry) {
        registry.add("DEMO_MCP_SERVER_ID", () -> "demo-mcp-server");
        registry.add("DEMO_MCP_SERVER_NAME", () -> "demo-mcp-tools");
        registry.add("DEMO_MCP_SERVER_PATH", MCP_SERVER::endpoint);
        registry.add("DEMO_MCP_RETRY_MAX", () -> "0");
    }

    @AfterEach
    void stopRunner() {
        agentHandler.stop();
        Runner.stop();
    }

    @AfterAll
    static void stopMcpServer() {
        MCP_SERVER.stop();
    }

    @Test
    void demoStartsLocalMcpServerAndRegistersItsTools() throws Exception {
        List<ToolInfo> toolInfos = Runner.resourceMgr().getMcpToolInfos(null, "demo-mcp-server", null, null,
                TagMatchStrategy.ANY, false, false);

        assertThat(toolInfos).extracting(ToolInfo::getName).containsExactly("demo_echo");

        Object tools = Runner.resourceMgr().getMcpTool("demo_echo", "demo-mcp-server", null, null, TagMatchStrategy.ANY,
                false);
        assertThat(tools).asList().hasSize(1);
        if (!(tools instanceof List<?> toolList)) {
            throw new AssertionError("Expected registered MCP tools");
        }
        Object tool = toolList.get(0);
        if (!(tool instanceof Tool demoTool)) {
            throw new AssertionError("Expected demo MCP tool");
        }
        Object invokeResult = demoTool.invoke(Map.of("text", "hello"));
        assertThat(invokeResult).isEqualTo(Map.of("result", "demo_echo:hello"));
    }
}
