/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A2A Message → ServeRequest inbound adapter. Outbound (QueryChunk → A2A Part)
 * is handled by {@link ChunkMapper} +
 * AgentEmitter.
 *
 * @since 0.1.0
 */
public class A2AProtocolAdapter {
    private static final Logger log = LoggerFactory.getLogger(A2AProtocolAdapter.class);

    private static final Map<String, String> ROLE_MAP = Map.of("ROLE_USER", "user", "ROLE_AGENT", "assistant",
            "ROLE_SYSTEM", "system");

    private static final String PARENT_TASK_ID = "runtime.parentTaskId";

    private static final String REMOTE_TOOL_INPUTS = "runtime.remoteToolInputs";

    /**
     * Metadata keys the server owns. They are stripped from inbound client metadata so a caller
     * cannot forge server-produced facts by naming a key the same way.
     */
    private static final List<String> RESERVED_METADATA_KEYS = List.of(PARENT_TASK_ID, REMOTE_TOOL_INPUTS,
            "runtime.remoteBatchId", "runtime.remoteToolResults", "runtime.deadlineMillisEpoch");

    private static final String RUNTIME_A2A_PREFIX = "runtime.a2a.";

    /**
     * Existing sync HTTP push-notification negotiation metadata. It predates the async control
     * namespace and keeps its behavior only when push notifications are explicitly enabled;
     * otherwise every {@code runtime.a2a.*} key is stripped from client input.
     */
    private static final Set<String> LEGACY_PUSH_METADATA_KEYS = Set.of("runtime.a2a.callbackUrl",
            "runtime.a2a.callbackId", "runtime.a2a.callbackToken");

    private static final Set<String> FORGED_HEADER_KEYS = Set.of("authorization", "x-authorization",
            "x-origin-authorization", "proxy-authorization", "x-api-key", "cookie", "set-cookie", "x-user-id",
            "x-tenant-id", "x-space-id", "x-trace-id", "x-source-service-id");

    private static final Set<String> FORGED_IDENTITY_KEYS = Set.of("userid", "tenantid", "spaceid", "agentid");

    private final boolean isLegacyPushMetadataPreserved;

    /**
     * Creates an adapter that strips every {@code runtime.a2a.*} key from client input.
     */
    public A2AProtocolAdapter() {
        this(false);
    }

    /**
     * Creates an adapter with explicit control over the existing push-notification metadata
     * negotiation keys.
     *
     * @param isLegacyPushMetadataPreserved whether push notifications are enabled and the legacy
     *        callback negotiation keys keep their existing sync behavior
     */
    public A2AProtocolAdapter(boolean isLegacyPushMetadataPreserved) {
        this.isLegacyPushMetadataPreserved = isLegacyPushMetadataPreserved;
    }

    /**
     * Converts an A2A message context into an internal {@link ServeRequest}.
     *
     * @param ctx the A2A message context
     * @return the serve request
     */
    public ServeRequest toServeRequest(A2AMessageContext ctx) {
        ServeRequest req = new ServeRequest();
        req.setConversationId(ctx.getContextId());
        req.setModelName(A2aJsonRpcParamsParser.modelName(ctx.getMetadata()));
        req.setStream(false); // default non-streaming; overridden by executor for SendStreamingMessage

        // Preserve A2A protocol metadata: MessageSendParams.metadata()
        // headers → userId / spaceId / tenantId
        if (ctx.getHeaders() != null) {
            req.setUserId(ctx.getHeaders().getOrDefault("x-user-id", "anonymous"));
            req.setSpaceId(ctx.getHeaders().getOrDefault("x-space-id", "default"));
            if (ctx.getHeaders().containsKey("x-tenant-id")) {
                req.setTenantId(ctx.getHeaders().get("x-tenant-id"));
            }
        }

        // message.parts → text → content (passthrough, no JSON parsing)
        Message msg = ctx.getA2aMessage();
        TextExtraction extraction = extractText(msg.parts());
        String rawText = extraction.rawText();
        req.setMetadata(trustedMetadata(ctx, extraction.targetedInputs()));

        Map<String, Object> userMsg = new LinkedHashMap<>();
        userMsg.put("role", normalizeRole(msg.role().name()));
        userMsg.put("content", rawText);
        // message.parts → normalized part maps, order preserved
        List<Map<String, Object>> normalizedParts = extractParts(msg.parts());
        if (!normalizedParts.isEmpty()) {
            userMsg.put("parts", normalizedParts);
        }
        if (msg.metadata() != null) {
            userMsg.put("metadata", filterMessageMetadata(msg.metadata()));
        }
        req.setMessages(List.of(userMsg));

        log.info("A2A toServeRequest taskId={} contextId={} conversationId={} textLen={}", ctx.getTaskId(),
                ctx.getContextId(), req.getConversationId(), rawText != null ? rawText.length() : 0);

        return req;
    }

    /**
     * Normalizes SDK parts into the unified map representation:
     * kind = text/raw/url/data plus shared metadata fields, preserving inbound order.
     *
     * @param parts the inbound SDK message parts in wire order
     * @return the normalized part maps; unsupported part types are skipped
     */
    private List<Map<String, Object>> extractParts(List<Part<?>> parts) {
        List<Map<String, Object>> normalized = new ArrayList<>(parts.size());
        for (Part<?> part : parts) {
            Map<String, Object> entry = null;
            if (part instanceof TextPart textPart) {
                entry = new LinkedHashMap<>();
                entry.put("kind", "text");
                entry.put("text", textPart.text());
                copyMetadata(entry, textPart.metadata());
            } else if (part instanceof FilePart filePart && filePart.file() instanceof FileWithBytes withBytes) {
                entry = new LinkedHashMap<>();
                entry.put("kind", "raw");
                entry.put("bytesBase64", withBytes.bytes());
                entry.put("byteSize", decodedByteSize(withBytes.bytes()));
                putIfNotBlank(entry, "filename", withBytes.name());
                putIfNotBlank(entry, "mediaType", withBytes.mimeType());
                copyMetadata(entry, filePart.metadata());
            } else if (part instanceof FilePart filePart && filePart.file() instanceof FileWithUri withUri) {
                entry = new LinkedHashMap<>();
                entry.put("kind", "url");
                entry.put("url", withUri.uri());
                putIfNotBlank(entry, "filename", withUri.name());
                putIfNotBlank(entry, "mediaType", withUri.mimeType());
                copyMetadata(entry, filePart.metadata());
            } else if (part instanceof DataPart dataPart) {
                entry = new LinkedHashMap<>();
                entry.put("kind", "data");
                entry.put("data", dataPart.data());
                copyMetadata(entry, dataPart.metadata());
            } else {
                // unsupported part type: skipped, entry stays null
                log.warn("Skipping unsupported A2A part type {}", part.getClass().getName());
            }
            if (entry != null) {
                normalized.add(entry);
            }
        }
        return normalized;
    }

    private static long decodedByteSize(String bytesBase64) {
        if (bytesBase64 == null || bytesBase64.isEmpty()) {
            return 0L;
        }
        return Base64.getMimeDecoder().decode(bytesBase64).length;
    }

    private static void putIfNotBlank(Map<String, Object> entry, String key, String value) {
        if (value != null && !value.isBlank()) {
            entry.put(key, value);
        }
    }

    private void copyMetadata(Map<String, Object> entry, Map<String, Object> metadata) {
        if (metadata != null && !metadata.isEmpty()) {
            Map<String, Object> filtered = filterMessageMetadata(metadata);
            if (!filtered.isEmpty()) {
                entry.put("metadata", filtered);
            }
        }
    }

    private static TextExtraction extractText(List<Part<?>> parts) {
        StringBuilder rawText = new StringBuilder();
        Map<String, StringBuilder> grouped = new LinkedHashMap<>();
        boolean hasTargetedPart = false;
        boolean isEveryPartTargeted = true;
        for (Part<?> part : parts) {
            if (!(part instanceof TextPart textPart)) {
                continue;
            }
            rawText.append(textPart.text());
            Object rawToolCallId = textPart.metadata() != null ? textPart.metadata().get("toolCallId") : null;
            if (rawToolCallId instanceof String toolCallId && !toolCallId.isBlank()) {
                hasTargetedPart = true;
                grouped.computeIfAbsent(toolCallId, ignored -> new StringBuilder()).append(textPart.text());
            } else {
                isEveryPartTargeted = false;
            }
        }
        if (hasTargetedPart && !isEveryPartTargeted) {
            throw new IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_MIXED");
        }
        Map<String, String> targetedInputs = new LinkedHashMap<>();
        if (hasTargetedPart) {
            grouped.forEach((toolCallId, text) -> targetedInputs.put(toolCallId, text.toString()));
        }
        return new TextExtraction(rawText.toString(), targetedInputs);
    }

    private Map<String, Object> trustedMetadata(A2AMessageContext ctx, Map<String, String> targetedInputs) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (ctx.getMetadata() != null) {
            ctx.getMetadata().forEach((key, value) -> {
                if (!isClientForbiddenMetadataKey(key, true)) {
                    metadata.put(key, value);
                }
            });
        }
        // Consumed into ServeRequest.modelName; selection belongs only to this local invocation.
        metadata.remove("model_name");
        if (ctx.getTaskId() != null && !ctx.getTaskId().isBlank()) {
            metadata.put(PARENT_TASK_ID, ctx.getTaskId());
        }
        if (!targetedInputs.isEmpty()) {
            metadata.put(REMOTE_TOOL_INPUTS, targetedInputs);
        }
        return metadata;
    }

    private Map<String, Object> filterMessageMetadata(Map<String, Object> metadata) {
        Map<String, Object> filtered = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (!isClientForbiddenMetadataKey(key, false)) {
                filtered.put(key, value);
            }
        });
        return filtered;
    }

    private boolean isClientForbiddenMetadataKey(String key, boolean isStripIdentityAliases) {
        if (key == null) {
            return false;
        }
        if (RESERVED_METADATA_KEYS.contains(key)) {
            return true;
        }
        if (key.startsWith(RUNTIME_A2A_PREFIX)
                && !(isLegacyPushMetadataPreserved && LEGACY_PUSH_METADATA_KEYS.contains(key))) {
            return true;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (FORGED_HEADER_KEYS.contains(lower)) {
            return true;
        }
        return isStripIdentityAliases && FORGED_IDENTITY_KEYS.contains(lower);
    }

    static String normalizeRole(String raw) {
        return ROLE_MAP.getOrDefault(raw, raw.toLowerCase(Locale.ROOT));
    }

    private record TextExtraction(String rawText, Map<String, String> targetedInputs) {
    }
}
