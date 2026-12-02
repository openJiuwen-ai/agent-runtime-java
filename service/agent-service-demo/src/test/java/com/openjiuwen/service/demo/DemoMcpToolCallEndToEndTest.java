/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end test for the full MCP tool-calling pipeline of the demo agent.
 *
 * <p>It boots the demo service with the {@code mcp} profile pointed at a local mock MCP server and
 * drives one non-streaming {@code /v1/query} conversation through a deterministic in-memory model.
 * The model first emits a tool call, then produces a final answer once the tool result is observed.
 * Together the assertions cover the whole chain:</p>
 * <ol>
 *   <li>the agent's ability manager lists the MCP tool (the tool list handed to the model contains
 *       {@code demo_echo});</li>
 *   <li>the model issues a tool call against {@code demo_echo};</li>
 *   <li>the MCP server receives the {@code tools/call} invocation;</li>
 *   <li>the tool result is fed back into the conversation;</li>
 *   <li>the final assistant answer reflects the tool result.</li>
 * </ol>
 */
@SpringBootTest(classes = DemoAgentApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("mcp")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DemoMcpToolCallEndToEndTest {
    private static final String TEST_PROVIDER = "DemoMcpToolCallProvider";

    private static final String MCP_TOOL_NAME = "demo_echo";

    private static final String CONVERSATION_ID = "mcp-tool-c1";

    private static final AtomicBoolean FACTORY_REGISTERED = new AtomicBoolean(false);

    private static final AtomicInteger MODEL_TOOL_CALLS_EMITTED = new AtomicInteger(0);

    private static final List<String> TOOL_LISTS_SEEN_BY_MODEL = new CopyOnWriteArrayList<>();

    private static final SdkStreamableMcpTestServer MCP_SERVER = SdkStreamableMcpTestServer.start();

    static {
        if (FACTORY_REGISTERED.compareAndSet(false, true)) {
            Model.registerFactory(new ToolCallingModelFactory());
        }
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private AgentHandler agentHandler;

    private final ObjectMapper mapper = new ObjectMapper();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("openjiuwen.service.llm.provider", () -> TEST_PROVIDER);
        registry.add("openjiuwen.service.llm.api-key", () -> "test-key");
        registry.add("openjiuwen.service.llm.api-base", () -> "mirror://demo-mcp-tool-call");
        registry.add("openjiuwen.service.llm.model-name", () -> "test-model");
        registry.add("openjiuwen.service.llm.auto-discover", () -> "false");

        registry.add("DEMO_MCP_SERVER_ID", () -> "demo-mcp-e2e");
        registry.add("DEMO_MCP_SERVER_NAME", () -> "demo-mcp-e2e-tools");
        registry.add("DEMO_MCP_SERVER_PATH", MCP_SERVER::endpoint);
        registry.add("DEMO_MCP_RETRY_MAX", () -> "0");
        registry.add("DEMO_MCP_CIRCUIT_BREAKER_ENABLED", () -> "false");
    }

    @AfterAll
    void cleanup() {
        Runner.release(CONVERSATION_ID);
        agentHandler.stop();
        MCP_SERVER.stop();
        MODEL_TOOL_CALLS_EMITTED.set(0);
        TOOL_LISTS_SEEN_BY_MODEL.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void mcpToolCallFlowsThroughTheWholePipeline() throws Exception {
        ResponseEntity<String> resp = postQuery(
                Map.of("message", "请帮我 echo 一下 hello", "conversation_id", CONVERSATION_ID, "stream", false));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> json = mapper.readValue(resp.getBody(), Map.class);
        Map<String, Object> result = (Map<String, Object>) json.get("result");
        assertThat(result).containsEntry("role", "assistant");

        // (1) The agent's ability manager exposed the MCP tool to the model.
        assertThat(TOOL_LISTS_SEEN_BY_MODEL).as("model should receive the MCP tool in its tool list").isNotEmpty();
        assertThat(TOOL_LISTS_SEEN_BY_MODEL.get(0)).as("first tool list handed to the model must contain the MCP tool")
                .contains(MCP_TOOL_NAME);

        // (2) The model issued a tool call.
        assertThat(MODEL_TOOL_CALLS_EMITTED.get()).as("model should have emitted at least one tool call")
                .isGreaterThanOrEqualTo(1);

        // (3) The MCP server received the tools/call invocation with the forwarded arguments.
        assertThat(MCP_SERVER.toolCallCount()).as("MCP server should have been invoked").isGreaterThanOrEqualTo(1);
        assertThat(MCP_SERVER.lastToolCallText()).as("MCP server should receive the tool arguments").isEqualTo("hello");

        // (4) + (5) The tool result returned through the loop and shaped the final answer.
        assertThat(result.get("content")).asString().contains("demo_echo:hello");
    }

    private ResponseEntity<String> postQuery(Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity("/v1/query", new HttpEntity<>(body, headers), String.class);
    }

    private static final class ToolCallingModelFactory implements Model.ModelClientFactory {
        @Override
        public String providerName() {
            return TEST_PROVIDER;
        }

        @Override
        public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            return new ToolCallingModelClient(modelConfig, clientConfig);
        }
    }

    /**
     * Deterministic model: emits a {@code demo_echo} tool call on the first turn, then a final answer
     * that embeds the observed tool result on the next turn.
     */
    private static final class ToolCallingModelClient extends BaseModelClient {
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private ToolCallingModelClient(ModelRequestConfig modelConfig, ModelClientConfig modelClientConfig) {
            super(modelConfig, modelClientConfig);
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP, String model,
                Integer maxTokens, String stop, BaseOutputParser outputParser, Float timeout,
                Map<String, Object> kwargs) {
            TOOL_LISTS_SEEN_BY_MODEL.add(serializeTools(tools));

            List<Map<String, Object>> converted = new ArrayList<>(convertMessagesToDict(messages));
            String observedToolResult = converted.stream()
                    .filter(message -> "tool".equals(String.valueOf(message.get("role"))))
                    .map(message -> String.valueOf(message.get("content"))).reduce((first, second) -> second)
                    .orElse(null);

            if (observedToolResult != null) {
                return new AssistantMessage("已调用工具，工具返回: " + observedToolResult);
            }

            MODEL_TOOL_CALLS_EMITTED.incrementAndGet();
            ToolCall toolCall = ToolCall.builder().id("call-1").type("function").name(toolNameFromTools(tools))
                    .arguments("{\"text\":\"hello\"}").index(0).build();
            return AssistantMessage.builder().role("assistant").content("").toolCalls(List.of(toolCall)).build();
        }

        /**
         * Picks the MCP tool name as offered in the model's tool list. The ability manager exposes MCP tools
         * under a prefixed name ({@code mcp_<server>_<tool>}), and only calls under that name resolve at
         * execution time — a real model can only call the tools it sees, so the deterministic model must do
         * the same instead of emitting the bare server-side tool name.
         *
         * @param tools tool list handed to the model by the agent loop, shape unspecified
         * @return the offered tool name containing the MCP tool name, or the bare MCP tool name as fallback
         */
        private static String toolNameFromTools(Object tools) {
            if (tools != null) {
                try {
                    List<?> toolList = MAPPER.convertValue(tools, List.class);
                    for (Object candidate : toolList) {
                        if (candidate instanceof Map<?, ?> tool
                                && String.valueOf(tool.get("name")).contains(MCP_TOOL_NAME)) {
                            return String.valueOf(tool.get("name"));
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                    // Fall back to the bare MCP tool name below.
                }
            }
            return MCP_TOOL_NAME;
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser outputParser, Float timeout,
                Map<String, Object> kwargs) {
            return List.<AssistantMessageChunk>of().iterator();
        }

        private static String serializeTools(Object tools) {
            if (tools == null) {
                return "";
            }
            try {
                return MAPPER.writeValueAsString(tools);
            } catch (Exception ex) {
                return String.valueOf(tools);
            }
        }

        @Override
        public ImageGenerationResponse generateImage(List<UserMessage> messages, String model, String size,
                String negativePrompt, int n, boolean promptExtend, boolean watermark, int seed,
                Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AudioGenerationResponse generateSpeech(List<UserMessage> messages, String model, String voice,
                String languageType, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VideoGenerationResponse generateVideo(List<UserMessage> messages, String imgUrl, String audioUrl,
                String model, String size, String resolution, int duration, boolean promptExtend, boolean watermark,
                String negativePrompt, Integer seed, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }
    }
}
