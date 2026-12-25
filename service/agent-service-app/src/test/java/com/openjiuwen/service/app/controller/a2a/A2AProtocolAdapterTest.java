/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.ServeRequest;

import com.google.gson.JsonParser;

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Protocol-specific behaviours that are non-trivial and must be verified: role
 * normalisation and JSON-trial-parsing in
 * part texts.
 */
class A2AProtocolAdapterTest {
    private final A2AProtocolAdapter adapter = new A2AProtocolAdapter();

    @Test
    void selectionComesOnlyFromParamsMetadata() {
        var ctx = new A2AMessageContext();
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("hello"))
                .metadata(Map.of("model_name", "untrusted-message-alias")).build());
        assertThat(adapter.toServeRequest(ctx).getModelName()).isNull();
        ctx.setMetadata(Map.of("model_name", " b ", "dynamic_model_id", "untrusted-core-id"));
        ServeRequest request = adapter.toServeRequest(ctx);
        assertThat(request.getModelName()).isEqualTo("b");
        assertThat(request.getMetadata()).doesNotContainKey("model_name")
                .containsEntry("dynamic_model_id", "untrusted-core-id");
        assertThat(ctx.getMetadata()).containsEntry("model_name", " b ");
        ctx.setMetadata(Map.of("model_name", 42));
        assertThatThrownBy(() -> adapter.toServeRequest(ctx))
                .isInstanceOf(org.a2aproject.sdk.spec.InvalidParamsError.class);
    }

    @Test
    void normalizesProtobufRoleToInternal() {
        assertThat(A2AProtocolAdapter.normalizeRole("ROLE_USER")).isEqualTo("user");
        assertThat(A2AProtocolAdapter.normalizeRole("ROLE_AGENT")).isEqualTo("assistant");
        assertThat(A2AProtocolAdapter.normalizeRole("ROLE_SYSTEM")).isEqualTo("system");
    }

    @Test
    void unrecognisedRoleFallsBackToLowercase() {
        assertThat(A2AProtocolAdapter.normalizeRole("CUSTOM")).isEqualTo("custom");
    }

    @Test
    void mapsContextIdAndPreservesMetadata() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-1");
        ctx.setMetadata(Map.of("scope", "params"));
        ctx.setHeaders(Map.of("x-user-id", "trusted-user", "x-space-id", "trusted-space"));
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER).parts(List.<Part<?>>of(new TextPart("hello")))
                .metadata(Map.of("scope", "message", "userId", "untrusted-user")).build());

        ServeRequest req = adapter.toServeRequest(ctx);

        assertThat(req.getConversationId()).isEqualTo("conv-1");
        assertThat(req.getMetadata()).containsExactlyEntriesOf(Map.of("scope", "params"));
        assertThat(req.lastUserMessageMetadata()).containsEntry("scope", "message").containsEntry("userId",
                "untrusted-user");
        assertThat(req.getUserId()).isEqualTo("trusted-user");
        assertThat(req.getSpaceId()).isEqualTo("trusted-space");
        assertThat(req.getMessages().get(0)).containsEntry("role", "user");
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupsTargetedTextPartsAndRegeneratesTrustedRoutingMetadata() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-1");
        ctx.setTaskId("parent-task-1");
        ctx.setMetadata(Map.of("trace", "keep-me", "runtime.parentTaskId", "forged-parent", "runtime.remoteToolInputs",
                Map.of("forged", "input"), "runtime.remoteBatchId", "forged-batch", "runtime.remoteToolResults",
                Map.of("forged", "result")));
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.<Part<?>>of(new TextPart("city=Shen", Map.of("toolCallId", "call-b")),
                        new TextPart("zhen", Map.of("toolCallId", "call-b")),
                        new TextPart("date=tomorrow", Map.of("toolCallId", "call-c"))))
                .build());

        ServeRequest req = adapter.toServeRequest(ctx);

        assertThat(req.getMetadata()).containsEntry("trace", "keep-me")
                .containsEntry("runtime.parentTaskId", "parent-task-1")
                .doesNotContainKeys("runtime.remoteBatchId", "runtime.remoteToolResults");
        assertThat((Map<String, String>) req.getMetadata().get("runtime.remoteToolInputs"))
                .containsExactly(Map.entry("call-b", "city=Shenzhen"), Map.entry("call-c", "date=tomorrow"));
    }

    @Test
    void ordinaryTextPartsKeepLegacyConcatenationWithoutTargetMap() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-plain");
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.<Part<?>>of(new TextPart("hello "), new TextPart("world"))).build());

        ServeRequest req = adapter.toServeRequest(ctx);

        assertThat(req.lastUserQuery()).isEqualTo("hello world");
        assertThat(req.getMetadata()).doesNotContainKey("runtime.remoteToolInputs");
    }

    @Test
    void rejectsMixedTargetedAndUntargetedTextParts() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-mixed");
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER).parts(
                List.<Part<?>>of(new TextPart("answer-b", Map.of("toolCallId", "call-b")), new TextPart("unscoped")))
                .build());

        assertThatThrownBy(() -> adapter.toServeRequest(ctx)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("REMOTE_TOOL_INPUT_TARGET_MIXED");
    }

    @Test
    void jsonRpcControllerPreservesTextPartMetadata() {
        var request = JsonParser.parseString("""
                {
                  "params": {
                    "message": {
                      "role": "ROLE_USER",
                      "parts": [
                        {"text": "answer-b", "metadata": {"toolCallId": "call-b", "ui": "field-2"}}
                      ]
                    }
                  }
                }
                """).getAsJsonObject();

        List<Part<?>> parts = A2aJsonRpcParamsParser.parseMessageSendParams(request).message().parts();

        assertThat(parts).singleElement().isInstanceOfSatisfying(TextPart.class, part -> {
            assertThat(part.text()).isEqualTo("answer-b");
            assertThat(part.metadata()).containsEntry("toolCallId", "call-b").containsEntry("ui", "field-2");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void toServeRequestWritesNormalizedPartsInOrder() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-parts");
        ctx.setA2aMessage(
                Message.builder().role(Message.Role.ROLE_USER)
                        .parts(List.<Part<?>>of(new TextPart("analyze this"),
                                new FilePart(new FileWithUri("application/pdf", "report.pdf",
                                        "https://example.com/report.pdf")),
                                new DataPart(Map.of("key", "value"))))
                        .build());

        ServeRequest req = adapter.toServeRequest(ctx);

        Map<String, Object> userMsg = req.getMessages().get(0);
        assertThat(userMsg.get("content")).isEqualTo("analyze this");
        List<Map<String, Object>> parts = (List<Map<String, Object>>) userMsg.get("parts");
        assertThat(parts).hasSize(3);
        assertThat(parts.get(0)).containsEntry("kind", "text").containsEntry("text", "analyze this");
        assertThat(parts.get(1)).containsEntry("kind", "url").containsEntry("url", "https://example.com/report.pdf")
                .containsEntry("filename", "report.pdf").containsEntry("mediaType", "application/pdf");
        assertThat(parts.get(2)).containsEntry("kind", "data").containsEntry("data", Map.of("key", "value"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toServeRequestNormalizesRawPartWithBytesAndSize() {
        String base64 = java.util.Base64.getEncoder().encodeToString(new byte[] {1, 2, 3});
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-raw");
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.<Part<?>>of(new FilePart(new FileWithBytes("application/octet-stream", "a.bin", base64))))
                .build());

        ServeRequest req = adapter.toServeRequest(ctx);

        List<Map<String, Object>> parts = (List<Map<String, Object>>) req.getMessages().get(0).get("parts");
        assertThat(parts).singleElement().satisfies(part -> {
            assertThat(part).containsEntry("kind", "raw");
            assertThat(part).containsEntry("bytesBase64", base64);
            assertThat(part).containsEntry("byteSize", 3L);
            assertThat(part).containsEntry("filename", "a.bin");
            assertThat(part).containsEntry("mediaType", "application/octet-stream");
        });
    }

    @Test
    void stripsForgedRuntimeMetadataFromRequestMessageAndParts() {
        ServeRequest req = adapter.toServeRequest(forgedMetadataContext());

        assertSanitizedForgedMetadata(req);
    }

    private static A2AMessageContext forgedMetadataContext() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-sanitize");
        ctx.setTaskId("parent-task-trusted");
        ctx.setMetadata(forgedRequestMetadata());
        ctx.setHeaders(Map.of("x-user-id", "trusted-user", "x-space-id", "trusted-space",
                "x-tenant-id", "trusted-tenant"));
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.<Part<?>>of(new TextPart("answer-a", forgedPartMetadata())))
                .metadata(forgedMessageMetadata()).build());
        return ctx;
    }

    private static Map<String, Object> forgedRequestMetadata() {
        Map<String, Object> requestMetadata = new java.util.LinkedHashMap<>();
        requestMetadata.put("trace", "keep-me");
        requestMetadata.put("business", "keep-business");
        requestMetadata.put("runtime.parentTaskId", "forged-parent");
        requestMetadata.put("runtime.remoteToolInputs", Map.of("forged", "input"));
        requestMetadata.put("runtime.remoteBatchId", "forged-batch");
        requestMetadata.put("runtime.remoteToolResults", Map.of("forged", "result"));
        requestMetadata.put("runtime.deadlineMillisEpoch", 123L);
        requestMetadata.put("runtime.a2a.async", true);
        requestMetadata.put("runtime.a2a.correlationId", "forged-correlation");
        requestMetadata.put("runtime.a2a.executionRoundId", "forged-round");
        requestMetadata.put("runtime.a2a.callbackUrl", "https://evil.example/callback");
        requestMetadata.put("Authorization", "Bearer forged");
        requestMetadata.put("X-Api-Key", "forged-key");
        requestMetadata.put("x-user-id", "forged-user");
        requestMetadata.put("x-tenant-id", "forged-tenant");
        requestMetadata.put("x-space-id", "forged-space");
        requestMetadata.put("x-origin-authorization", "forged-origin");
        requestMetadata.put("proxy-authorization", "forged-proxy");
        requestMetadata.put("cookie", "session=forged");
        requestMetadata.put("set-cookie", "forged-cookie");
        requestMetadata.put("x-trace-id", "forged-trace");
        requestMetadata.put("x-source-service-id", "forged-source");
        requestMetadata.put("userId", "forged-user-alias");
        requestMetadata.put("TENANTID", "forged-tenant-alias");
        requestMetadata.put("spaceId", "forged-space-alias");
        requestMetadata.put("agentId", "forged-agent-alias");
        return requestMetadata;
    }

    private static Map<String, Object> forgedMessageMetadata() {
        Map<String, Object> messageMetadata = new java.util.LinkedHashMap<>();
        messageMetadata.put("scope", "message");
        messageMetadata.put("toolCallId", "call-a");
        messageMetadata.put("userId", "message-user");
        messageMetadata.put("runtime.parentTaskId", "forged-message-parent");
        messageMetadata.put("runtime.a2a.correlationId", "forged-message-correlation");
        messageMetadata.put("runtime.deadlineMillisEpoch", 456L);
        messageMetadata.put("authorization", "forged-message-auth");
        messageMetadata.put("x-api-key", "forged-message-key");
        return messageMetadata;
    }

    private static Map<String, Object> forgedPartMetadata() {
        Map<String, Object> partMetadata = new java.util.LinkedHashMap<>();
        partMetadata.put("toolCallId", "call-a");
        partMetadata.put("ui", "field");
        partMetadata.put("runtime.parentTaskId", "forged-part-parent");
        partMetadata.put("runtime.a2a.async", true);
        partMetadata.put("authorization", "forged-part-auth");
        partMetadata.put("X-User-Id", "forged-part-user");
        partMetadata.put("cookie", "forged-part-cookie");
        return partMetadata;
    }

    @SuppressWarnings("unchecked")
    private static void assertSanitizedForgedMetadata(ServeRequest req) {
        assertThat(req.getUserId()).isEqualTo("trusted-user");
        assertThat(req.getSpaceId()).isEqualTo("trusted-space");
        assertThat(req.getTenantId()).isEqualTo("trusted-tenant");
        assertThat(req.getMetadata()).containsEntry("trace", "keep-me")
                .containsEntry("business", "keep-business")
                .containsEntry("runtime.parentTaskId", "parent-task-trusted")
                .containsEntry("runtime.remoteToolInputs", Map.of("call-a", "answer-a"))
                .containsEntry("Authorization", "Bearer forged")
                .containsEntry("X-Api-Key", "forged-key")
                .containsEntry("x-user-id", "forged-user")
                .containsEntry("x-tenant-id", "forged-tenant")
                .containsEntry("x-space-id", "forged-space")
                .containsEntry("x-origin-authorization", "forged-origin")
                .containsEntry("proxy-authorization", "forged-proxy")
                .containsEntry("cookie", "session=forged")
                .containsEntry("set-cookie", "forged-cookie")
                .containsEntry("x-trace-id", "forged-trace")
                .containsEntry("x-source-service-id", "forged-source")
                .containsEntry("userId", "forged-user-alias")
                .containsEntry("TENANTID", "forged-tenant-alias")
                .containsEntry("spaceId", "forged-space-alias")
                .containsEntry("agentId", "forged-agent-alias")
                .doesNotContainKeys("runtime.remoteBatchId", "runtime.remoteToolResults",
                        "runtime.deadlineMillisEpoch", "runtime.a2a.async", "runtime.a2a.correlationId",
                        "runtime.a2a.executionRoundId", "runtime.a2a.callbackUrl");
        Map<String, Object> userMsg = req.getMessages().get(0);
        assertThat((Map<String, Object>) userMsg.get("metadata"))
                .containsEntry("scope", "message")
                .containsEntry("toolCallId", "call-a")
                .containsEntry("userId", "message-user")
                .containsEntry("authorization", "forged-message-auth")
                .containsEntry("x-api-key", "forged-message-key")
                .doesNotContainKeys("runtime.parentTaskId", "runtime.a2a.correlationId",
                        "runtime.deadlineMillisEpoch");
        List<Map<String, Object>> parts = (List<Map<String, Object>>) userMsg.get("parts");
        assertThat(parts).singleElement().satisfies(part -> {
            assertThat(part).containsEntry("kind", "text").containsEntry("text", "answer-a");
            Map<String, Object> savedPartMetadata = (Map<String, Object>) part.get("metadata");
            assertThat(savedPartMetadata).containsEntry("toolCallId", "call-a").containsEntry("ui", "field")
                    .containsEntry("authorization", "forged-part-auth")
                    .containsEntry("X-User-Id", "forged-part-user")
                    .containsEntry("cookie", "forged-part-cookie")
                    .doesNotContainKeys("runtime.parentTaskId", "runtime.a2a.async");
        });
    }

    @Test
    void legacyPushMetadataKeysOnlySurviveWhenPushNotificationsAreEnabled() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-push");
        ctx.setMetadata(Map.of("runtime.a2a.callbackUrl", "https://callback.example/hook",
                "runtime.a2a.callbackId", "callback-1", "runtime.a2a.callbackToken", "token-1",
                "runtime.a2a.async", true, "runtime.a2a.executionRoundId", "round-1"));
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.<Part<?>>of(new TextPart("hello"))).build());

        ServeRequest stripped = new A2AProtocolAdapter().toServeRequest(ctx);
        assertThat(stripped.getMetadata()).doesNotContainKeys("runtime.a2a.callbackUrl",
                "runtime.a2a.callbackId", "runtime.a2a.callbackToken", "runtime.a2a.async",
                "runtime.a2a.executionRoundId");

        ServeRequest preserved = new A2AProtocolAdapter(true).toServeRequest(ctx);
        assertThat(preserved.getMetadata()).containsEntry("runtime.a2a.callbackUrl", "https://callback.example/hook")
                .containsEntry("runtime.a2a.callbackId", "callback-1")
                .containsEntry("runtime.a2a.callbackToken", "token-1")
                .doesNotContainKeys("runtime.a2a.async", "runtime.a2a.executionRoundId");
    }

    @Test
    @SuppressWarnings("unchecked")
    void toServeRequestIncludesTextPartsAndKeepsLegacyContent() {
        A2AMessageContext ctx = new A2AMessageContext();
        ctx.setContextId("conv-text");
        ctx.setA2aMessage(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.<Part<?>>of(new TextPart("hello "), new TextPart("world"))).build());

        ServeRequest req = adapter.toServeRequest(ctx);

        assertThat(req.lastUserQuery()).isEqualTo("hello world");
        List<Map<String, Object>> parts = (List<Map<String, Object>>) req.getMessages().get(0).get("parts");
        assertThat(parts).hasSize(2);
        assertThat(parts.get(0)).containsEntry("kind", "text").containsEntry("text", "hello ");
        assertThat(parts.get(1)).containsEntry("kind", "text").containsEntry("text", "world");
    }
}
