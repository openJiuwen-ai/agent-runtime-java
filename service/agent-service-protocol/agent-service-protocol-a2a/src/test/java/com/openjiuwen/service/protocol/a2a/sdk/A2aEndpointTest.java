/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.protocol.a2a.autoconfigure.A2aProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.a2a.spi.A2aMessageCustomizer;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;

import reactor.core.publisher.Flux;

import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks JSON-RPC routing, error mapping and event framing.
 *
 * @since 0.1.6
 */
class A2aEndpointTest {
    private static final String PATH = "/engine/a2a/travel";
    private static final String POST = """
            {"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":
            {"messageId":"m1","contextId":"C1","role":"ROLE_USER","parts":[{"text":"book"}]}}}""";
    private static final String QUERY = """
            {"jsonrpc":"2.0","id":2,"method":"GetTask","params":{"id":"%s"}}""";
    private static final TrustedSubject USER = new TrustedSubject("t", "u", "s", null);

    private final ObjectMapper json = new ObjectMapper();
    private final A2aProtocolIntegrationTest.Script engine = new A2aProtocolIntegrationTest.Script();
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withUserConfiguration(Web.class).withBean(RuntimeEngine.class, () -> engine)
            .withConfiguration(AutoConfigurations.of(A2aProtocolAutoConfiguration.class))
            .withPropertyValues("openjiuwen.service.engine.a2a.enabled=true",
                    "openjiuwen.service.engine.a2a.advertised-agents=travel",
                    "openjiuwen.service.engine.a2a.agents=other",
                    "openjiuwen.service.engine.a2a.public-base-url=https://gateway.example/agent");

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Web {
    }

    @Test
    void sdkCanReadTheCardSendAndGetAndCancelIsReadOnly() {
        runner.run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var card = mvc.perform(get(PATH + "/.well-known/agent-card.json").requestAttr(EntryAccess.SUBJECT, USER))
                    .andExpect(status().isOk()).andReturn().getResponse();
            AgentCard decoded = JsonUtil.fromJson(card.getContentAsString(), AgentCard.class);
            assertThat(decoded.supportedInterfaces().get(0).url()).isEqualTo("https://gateway.example/agent/travel");
            assertThat(decoded.capabilities().streaming()).isTrue();
            assertThat(decoded.capabilities().pushNotifications()).isFalse();
            mvc.perform(get("/engine/a2a/other/.well-known/agent-card.json").requestAttr(EntryAccess.SUBJECT, USER))
                    .andExpect(status().isNotFound());
            // Use the SDK's protobuf defaults, including absent session and empty part metadata.
            Message message = Message.builder().role(Message.Role.ROLE_USER).messageId("M1")
                    .parts(new TextPart("book")).build();
            String sent = rpc(mvc, JSONRPCUtils.toJsonRPCRequest("rpc1", "SendMessage",
                    ProtoUtils.ToProto.sendMessageRequest(new MessageSendParams(message, null, null))));
            Task waiting = assertInstanceOf(Task.class, JSONRPCUtils.parseResponseBody(sent, "SendMessage")
                    .getResult());
            assertThat(waiting.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
            assertThat(sent).doesNotContain("secret", "private", "tenant", "userId");
            assertThat(waiting.contextId()).isNotBlank().isEqualTo(engine.inputs.get(0).sessionId());
            String query = JSONRPCUtils.toJsonRPCRequest("rpc2", "GetTask",
                    ProtoUtils.ToProto.getTaskRequest(new TaskQueryParams(waiting.id())));
            String cancel = QUERY.formatted(waiting.id()).replace("GetTask", "CancelTask");
            assertThat(json.readTree(rpc(mvc, cancel)).at("/error/code").asInt()).isEqualTo(-32002);
            var unauthorized = post(PATH)
                    .requestAttr(EntryAccess.SUBJECT, new TrustedSubject("t", "u", "elsewhere", null))
                    .contentType(MediaType.APPLICATION_JSON).content(cancel);
            assertThat(json.readTree(perform(mvc, unauthorized)).at("/error/code").asInt()).isEqualTo(-32001);
            String other = perform(mvc, post("/engine/a2a/other").requestAttr(EntryAccess.SUBJECT, USER)
                    .contentType(MediaType.APPLICATION_JSON).content(query));
            assertThat(json.readTree(other).at("/error/code").asInt()).isEqualTo(-32001);
            String get = rpc(mvc, query);
            assertThat(JSONRPCUtils.parseResponseBody(get, "GetTask").getResult()).isEqualTo(waiting);
            assertThat(engine.inputs).hasSize(1);
        });
    }

    @Test
    void customizationLeavesBindingAndInputIntact() {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        A2aMessageCustomizer plugin = new A2aMessageCustomizer() {
            @Override
            public MessageSendParams onRequest(String agent, TrustedSubject caller, MessageSendParams params) {
                assertThat(agent).isEqualTo("travel");
                assertThat(caller).isEqualTo(USER);
                requests.incrementAndGet();
                Message message = Message.builder(params.message()).parts(new TextPart("custom")).build();
                return new MessageSendParams(message, params.configuration(), params.metadata());
            }

            @Override
            public StreamingEventKind onResponse(String agent, TrustedSubject caller, StreamingEventKind event) {
                int turn = deliveries.incrementAndGet();
                if (turn == 1 && event instanceof Task task) {
                    ((Map<?, ?>) task.metadata().get(A2aTaskMapper.RUNTIME)).clear();
                    return Task.builder(task).metadata(Map.of("customer", "travel")).build();
                }
                if (turn == 3) {
                    engine.projection.accept(A2aProtocolIntegrationTest.closed(engine.inputs.get(0), 3));
                }
                return event;
            }
        };
        runner.withBean(A2aMessageCustomizer.class, () -> plugin).run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            Task sent = assertInstanceOf(Task.class, JSONRPCUtils.parseResponseBody(rpc(mvc, POST), "SendMessage")
                    .getResult());
            assertThat(sent.metadata()).containsEntry("customer", "travel");
            String query = QUERY.formatted(sent.id());
            Task stored = assertInstanceOf(Task.class, JSONRPCUtils.parseResponseBody(rpc(mvc, query), "GetTask")
                    .getResult());
            assertThat(stored.metadata()).doesNotContainKey("customer");
            assertThat(A2aTaskMapper.binding(stored).goalId()).isEqualTo("G1");
            String replay = rpc(mvc, query.replace("GetTask", "SubscribeToTask"));
            assertThat(replay).contains("TASK_STATE_INPUT_REQUIRED", "TASK_STATE_COMPLETED");
            assertThat(requests).hasValue(1);
            assertThat(deliveries).hasValue(4);
            assertThat(engine.inputs).singleElement().satisfies(input -> assertThat(input.text()).isEqualTo("custom"));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualSseUsesSdkEnvelopesWithArtifactBeforeTerminal(boolean isCustomized) {
        engine.events = input -> Flux.just(A2aProtocolIntegrationTest.event(input, 1, EventType.MESSAGE, "answer"),
                A2aProtocolIntegrationTest.event(input, 2, EventType.RESULT, "answer"),
                A2aProtocolIntegrationTest.closed(input, 3));
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        var config = isCustomized ? runner.withBean(A2aMessageCustomizer.class, () -> new A2aMessageCustomizer() {
            @Override
            public MessageSendParams onRequest(String agent, TrustedSubject caller, MessageSendParams params) {
                requests.incrementAndGet();
                return params;
            }

            @Override
            public StreamingEventKind onResponse(String agent, TrustedSubject caller, StreamingEventKind event) {
                deliveries.incrementAndGet();
                return event;
            }
        }) : runner;
        config.run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String wire = rpc(mvc, POST.replace("SendMessage", "SendStreamingMessage"));
            List<Object> events = new ArrayList<>();
            for (String line : wire.split("\n")) {
                if (line.startsWith("data: ")) {
                    events.add(JsonUtil.fromJson(line.substring(6), SendStreamingMessageResponse.class).getResult());
                }
            }
            assertThat(requests).hasValue(isCustomized ? 1 : 0);
            assertThat(deliveries).hasValue(isCustomized ? 3 : 0);
            assertThat(events).hasSize(3);
            assertThat(events.get(0)).isInstanceOf(Task.class);
            assertThat(events.get(1)).isInstanceOf(TaskArtifactUpdateEvent.class);
            assertThat(assertInstanceOf(TaskStatusUpdateEvent.class, events.get(2)).status().state())
                    .isEqualTo(TaskState.TASK_STATE_COMPLETED);
        });
    }

    @Test
    void deliveryFailureDoesNotRetryTheSendOrFailTheTask() {
        AtomicInteger calls = new AtomicInteger();
        runner.withBean(A2aMessageCustomizer.class, () -> new A2aMessageCustomizer() {
            @Override
            public StreamingEventKind onResponse(String agent, TrustedSubject caller, StreamingEventKind event) {
                if (calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("private");
                }
                return event;
            }
        }).run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            assertThat(rpc(mvc, POST)).contains("error").doesNotContain("private");
            assertThat(rpc(mvc, QUERY.formatted("G1"))).contains("TASK_STATE_INPUT_REQUIRED");
            assertThat(engine.inputs).hasSize(1);
            assertThat(calls).hasValue(2);
        });
    }

    @Test
    void reservedKeysUnknownMethodsAndCallbacksCannotReachTheSdk() {
        runner.run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            mvc.perform(post(PATH).header("X-User-Id", "forged").contentType(MediaType.APPLICATION_JSON)
                    .content(POST)).andExpect(status().isUnauthorized());
            for (String body : List.of(POST.replace("\"message\":", "\"tenant\":\"forged\",\"message\":"),
                    POST.replace("\"text\":", "\"metadata\":{\"private\":true},\"text\":"),
                    POST.replace("\"text\":", "\"filename\":\"hidden\",\"text\":"),
                    POST.replace("\"messageId\"", "\"metadata\":{\"openjiuwen.runtime\":{}},\"messageId\""),
                    POST.replace("\"message\":", "\"metadata\":{\"openjiuwen.runtime\":{}},\"message\":"),
                    POST.replace("\"message\":", "\"configuration\":{\"taskPushNotificationConfig\":{}},\"message\":"),
                    POST.replace("SendMessage", "ListTasks"), POST.replace("SendMessage",
                            "CreateTaskPushNotificationConfig"))) {
                JsonNode result = json.readTree(rpc(mvc, body));
                assertThat(result.get("id").asInt()).isEqualTo(1);
                assertThat(result.has("error")).isTrue();
            }
            assertThat(engine.inputs).isEmpty();
        });
    }

    private static String rpc(MockMvc mvc, String json) throws Exception {
        return perform(mvc, post(PATH).requestAttr(EntryAccess.SUBJECT, USER)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String perform(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        var result = mvc.perform(request).andReturn();
        result.getAsyncResult(10000);
        return new String(mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
