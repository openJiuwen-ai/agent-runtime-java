/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.protocol.a2a.autoconfigure.A2aProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.a2a.transport.A2aEndpoint;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class A2aEndpointTest {
    private static final String PATH = "/engine/a2a/travel";
    private static final String POST = """
            {"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":
            {"messageId":"m1","contextId":"C1","role":"ROLE_USER","parts":[{"text":"book"}]}}}""";
    private static final String QUERY = """
            {"jsonrpc":"2.0","id":2,"method":"GetTask","params":{"id":"%s"}}""";
    private static final TrustedSubject USER = new TrustedSubject("t", "u", "s");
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
            assertThat(context).hasSingleBean(A2aEndpoint.class).doesNotHaveBean(TaskStore.class);
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var card = mvc.perform(get(PATH + "/.well-known/agent-card.json").requestAttr(EntryAccess.SUBJECT, USER))
                    .andExpect(status().isOk()).andReturn().getResponse();
            AgentCard decoded = JsonUtil.fromJson(card.getContentAsString(), AgentCard.class);
            assertThat(decoded.supportedInterfaces().get(0).url()).isEqualTo("https://gateway.example/agent/travel");
            assertThat(decoded.capabilities().streaming()).isTrue();
            assertThat(decoded.capabilities().pushNotifications()).isFalse();
            mvc.perform(get("/engine/a2a/other/.well-known/agent-card.json").requestAttr(EntryAccess.SUBJECT, USER))
                    .andExpect(status().isNotFound());
            String sent = rpc(mvc, POST);
            Task waiting = (Task) JSONRPCUtils.parseResponseBody(sent, "SendMessage").getResult();
            assertThat(waiting.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
            assertThat(sent).doesNotContain("secret", "private", "tenant", "userId");
            String query = QUERY.formatted(waiting.id());
            String cancel = query.replace("GetTask", "CancelTask");
            assertThat(json.readTree(rpc(mvc, cancel)).at("/error/code").asInt()).isEqualTo(-32002);
            var unauthorized = post(PATH).requestAttr(EntryAccess.SUBJECT, new TrustedSubject("t", "u", "elsewhere"))
                    .contentType(MediaType.APPLICATION_JSON).content(cancel);
            assertThat(json.readTree(perform(mvc, unauthorized)).at("/error/code").asInt()).isEqualTo(-32001);
            String other = perform(mvc, post("/engine/a2a/other").requestAttr(EntryAccess.SUBJECT, USER)
                    .contentType(MediaType.APPLICATION_JSON).content(query));
            assertThat(json.readTree(other).at("/error/code").asInt()).isEqualTo(-32001);
            String get = rpc(mvc, query);
            assertThat(json.readTree(get).at("/result/id").asText()).isEqualTo(waiting.id());
            assertThat(JSONRPCUtils.parseResponseBody(get, "GetTask").getResult()).isEqualTo(waiting);
            assertThat(engine.inputs).hasSize(1);
        });
    }

    @Test
    void acceptsTheExactSdkClientEncodingIncludingAbsentProtobufFields() {
        runner.run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            Message message = Message.builder().role(Message.Role.ROLE_USER).messageId("M1")
                    .parts(new TextPart("book")).build();
            // JSONRPCTransport serializes optional strings as empty and includes empty Part metadata.
            String request = JSONRPCUtils.toJsonRPCRequest("rpc1", "SendMessage",
                    ProtoUtils.ToProto.sendMessageRequest(new MessageSendParams(message, null, null)));
            Task waiting = (Task) JSONRPCUtils.parseResponseBody(rpc(mvc, request), "SendMessage").getResult();
            assertThat(waiting.contextId()).isNotBlank();
            assertThat(engine.inputs.get(0).sessionId()).isEqualTo(waiting.contextId());
            String query = JSONRPCUtils.toJsonRPCRequest("rpc2", "GetTask",
                    ProtoUtils.ToProto.getTaskRequest(new TaskQueryParams(waiting.id())));
            assertThat(JSONRPCUtils.parseResponseBody(rpc(mvc, query), "GetTask").getResult()).isEqualTo(waiting);
            assertThat(engine.inputs).hasSize(1);
        });
    }

    @Test
    void actualSseUsesSdkEnvelopesWithArtifactBeforeTerminal() {
        engine.events = input -> Flux.just(A2aProtocolIntegrationTest.event(input, 1, EventType.MESSAGE, "answer"),
                A2aProtocolIntegrationTest.event(input, 2, EventType.RESULT, "answer"));
        runner.run(context -> {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String wire = rpc(mvc, POST.replace("SendMessage", "SendStreamingMessage"));
            List<Object> events = new ArrayList<>();
            for (String line : wire.split("\n")) {
                if (line.startsWith("data: ")) {
                    events.add(JsonUtil.fromJson(line.substring(6), SendStreamingMessageResponse.class).getResult());
                }
            }
            assertThat(events).hasSize(3);
            Task first = (Task) events.get(0);
            assertThat(((TaskStatusUpdateEvent) events.get(2)).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            Task snapshot = (Task) JSONRPCUtils.parseResponseBody(rpc(mvc, QUERY.formatted(first.id())), "GetTask").getResult();
            assertThat(snapshot.artifacts()).hasSize(1);
            assertThat(snapshot.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(engine.inputs).hasSize(1);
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
                    POST.replace("SendMessage", "ListTasks"), POST.replace("SendMessage", "CreateTaskPushNotificationConfig"))) {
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
