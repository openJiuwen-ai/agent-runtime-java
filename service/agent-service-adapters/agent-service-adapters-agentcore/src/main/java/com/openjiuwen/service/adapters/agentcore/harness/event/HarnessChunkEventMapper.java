/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.file.SkillPackageFiles;
import com.openjiuwen.service.adapters.agentcore.harness.tools.SendFileToolkit;
import com.openjiuwen.service.e2a.bridge.ChunkEventMapper;
import com.openjiuwen.service.spec.dto.QueryChunk;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Maps the chunks of one execution to the visible events of the gateway text-stream contract, and accumulates the
 * text and tool events that the protocol layer persists as history.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/e2a} package. Its
 * references to agent-core's {@link UsageMetadata} and {@link ToolCall} are the reason this class lives in the
 * agent adapter and implements the protocol layer's {@link ChunkEventMapper} instead of staying in the protocol
 * layer.
 *
 * <p>One instance belongs to one {@code chat.send} request and is not safe for concurrent use.
 *
 * @since 2026-12-18
 */
public final class HarnessChunkEventMapper implements ChunkEventMapper {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Set<String> NON_TEXT_CHUNK_TYPES = Set.of(
            "llm_reasoning", "llm_usage", "task_output", "tool_output", "tool_call", "tool_result", "tool_update");

    private static final String EVENT_CONTEXT_USAGE = "context.usage";

    private final StringBuilder text = new StringBuilder();

    private final StringBuilder reasoning = new StringBuilder();

    private final StringBuilder pendingReasoning = new StringBuilder();

    private final Map<Integer, PendingToolCall> pendingToolCalls = new LinkedHashMap<>();

    private final Set<String> emittedToolCallIds = new HashSet<>();

    private final Set<String> emittedToolResultIds = new HashSet<>();

    private final List<Map<String, Object>> toolEvents = new ArrayList<>();

    private double reasoningUpdatedAt;

    private final int contextMax;

    private final String modelName;

    private final String deliverySessionId;

    private final FileDownloadTokens fileDownloadTokens;

    private int estimatedTokens;

    private int lastUsageTokens = -1;

    private int lastUsageMaximum = -1;

    private boolean isLastUsageEstimated;

    private boolean isActualUsageSeen;

    /**
     * Create a mapper without context accounting, for callers that do not track context usage.
     */
    public HarnessChunkEventMapper() {
        this(0, "");
    }

    /**
     * Create a mapper that reports context usage against the active model's context window.
     *
     * @param contextMax the model's context-window size in tokens, {@code 0} when unknown
     * @param modelName the model name reported in usage events
     */
    public HarnessChunkEventMapper(int contextMax, String modelName) {
        this(contextMax, modelName, "");
    }

    /**
     * Create a mapper bound to the gateway session that receives the events.
     *
     * <p>The delivery session id differs from the agent-core conversation id: file attachments must be addressed
     * to the session the browser knows.
     *
     * @param contextMax the model's context-window size in tokens, {@code 0} when unknown
     * @param modelName the model name reported in usage events
     * @param deliverySessionId the gateway session that receives the events
     */
    public HarnessChunkEventMapper(int contextMax, String modelName, String deliverySessionId) {
        this(contextMax, modelName, deliverySessionId, null);
    }

    /**
     * Create a mapper whose file events carry a signed download token, which the WebUI's file server requires.
     *
     * @param contextMax the model's context-window size in tokens, {@code 0} when unknown
     * @param modelName the model name reported in usage events
     * @param deliverySessionId the gateway session that receives the events
     * @param fileDownloadTokens issues the tokens, {@code null} for file events without a token
     */
    public HarnessChunkEventMapper(int contextMax, String modelName, String deliverySessionId,
            FileDownloadTokens fileDownloadTokens) {
        this.contextMax = Math.max(0, contextMax);
        this.modelName = modelName == null ? "" : modelName.strip();
        this.deliverySessionId = deliverySessionId == null ? "" : deliverySessionId;
        this.fileDownloadTokens = fileDownloadTokens;
    }

    @Override
    public List<Map<String, Object>> visibleEvents(QueryChunk chunk) {
        if (chunk == null || QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                || QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            return List.of();
        }
        String dataType = chunkDataType(chunk.getData());
        if ("llm_usage".equals(dataType) || EVENT_CONTEXT_USAGE.equals(dataType)) {
            return usageEvent(chunk.getData()).map(List::of).orElseGet(List::of);
        }
        if ("llm_reasoning".equals(dataType)) {
            String content = extractReasoning(chunk.getData());
            if (content.isEmpty()) {
                return List.of();
            }
            reasoning.append(content);
            pendingReasoning.append(content);
            reasoningUpdatedAt = now();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_type", "chat.reasoning");
            payload.put("content", content);
            payload.put("timestamp", reasoningUpdatedAt);
            return List.of(payload);
        }
        if ("tool_update".equals(dataType)) {
            Map<String, Object> update = new LinkedHashMap<>(railPayload(chunk.getData(), "tool_update"));
            update.put("event_type", "chat.tool_update");
            return List.of(update);
        }
        if ("tool_output".equals(dataType) || "tool_result".equals(dataType)) {
            Map<String, Object> event = toolResultEvent(Map.of("payload",
                    railPayload(chunk.getData(), "tool_result")));
            if (event.isEmpty()) {
                return List.of();
            }
            String id = text(event.get("tool_call_id"));
            if (!id.isBlank() && !emittedToolResultIds.add(id)) {
                return List.of();
            }
            rememberToolEvent(event);
            Map<String, Object> files = fileEvent(event);
            if (!files.isEmpty()) {
                rememberToolEvent(files);
                return List.of(event, files);
            }
            return List.of(event);
        }
        Object callData = "tool_call".equals(dataType)
                ? Map.of("payload", Map.of("tool_calls", List.of(railPayload(chunk.getData(), "tool_call"))))
                : chunk.getData();
        List<Map<String, Object>> calls = toolCallEvents(callData);
        if (!calls.isEmpty()) {
            if (!pendingReasoning.isEmpty()) {
                calls.get(0).put("reasoning_content", pendingReasoning.toString());
                calls.get(0).put("reasoning_updated_at", reasoningUpdatedAt);
                pendingReasoning.setLength(0);
            }
            calls.forEach(this::rememberToolEvent);
            return calls;
        }
        return delta(chunk).map(List::of).orElseGet(List::of);
    }

    @Override
    public void setEstimatedTokens(int tokens) {
        this.estimatedTokens = Math.max(0, tokens);
    }

    @Override
    public List<Map<String, Object>> closePendingTools(boolean isCancelled) {
        List<Map<String, Object>> ended = new ArrayList<>();
        for (Map<String, Object> call : List.copyOf(toolEvents)) {
            String id = text(call.get("tool_call_id"));
            if (!"chat.tool_call".equals(call.get("event_type")) || id.isBlank()
                    || !emittedToolResultIds.add(id)) {
                continue;
            }
            String code = isCancelled ? "TOOL_CANCELLED" : "TOOL_STREAM_ENDED";
            Map<String, Object> result = toolResultEvent(Map.of("payload", Map.of(
                    "tool_call_id", id, "tool_name", text(call.get("tool_name")),
                    "success", false, "result", Map.of("success", false, "code", code))));
            result.put("cancelled", isCancelled);
            rememberToolEvent(result);
            ended.add(result);
        }
        return List.copyOf(ended);
    }

    @Override
    public Map<String, Object> errorEvent(String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.error");
        payload.put("code", code == null || code.isBlank() ? "AGENT_STREAM_ERROR" : code);
        payload.put("error", message == null || message.isBlank()
                ? "Agent stream failed" : SensitiveDataFilter.sanitize(message));
        payload.put("content", text.toString());
        return payload;
    }

    @Override
    public Optional<Map<String, Object>> fallbackUsageEvent() {
        if (isActualUsageSeen || estimatedTokens <= 0 || sameUsage(estimatedTokens, contextMax, true)) {
            return Optional.empty();
        }
        lastUsageTokens = estimatedTokens;
        lastUsageMaximum = contextMax;
        isLastUsageEstimated = true;
        return Optional.of(contextUsage(estimatedTokens, contextMax, true, modelName));
    }

    @Override
    public Map<String, Object> finalEvent(boolean isCancelled) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.final");
        payload.put("content", text.toString());
        payload.put("is_complete", true);
        if (!pendingReasoning.isEmpty()) {
            payload.put("reasoning_content", pendingReasoning.toString());
            payload.put("reasoning_updated_at", reasoningUpdatedAt);
        }
        if (isCancelled) {
            payload.put("cancelled", true);
        }
        return payload;
    }

    @Override
    public String text() {
        return text.toString();
    }

    @Override
    public String pendingReasoning() {
        return pendingReasoning.toString();
    }

    /**
     * Time the reasoning text was last updated.
     *
     * @return epoch milliseconds of the latest reasoning chunk, {@code 0} when no reasoning was received
     */
    @Override
    public double reasoningUpdatedAt() {
        return reasoningUpdatedAt;
    }

    @Override
    public List<Map<String, Object>> toolEvents() {
        return toolEvents.stream().map(LinkedHashMap::new).map(Collections::unmodifiableMap).toList();
    }

    /**
     * Returns all visible model reasoning observed so far.
     *
     * @return all visible model reasoning observed so far
     */
    public String reasoning() {
        return reasoning.toString();
    }

    /**
     * Convert a non-terminal chunk into a visible {@code chat.delta} when it carries text.
     *
     * @param chunk a result delivered by the orchestrator
     * @return the delta event, empty when the chunk carries no text
     */
    public Optional<Map<String, Object>> delta(QueryChunk chunk) {
        if (chunk == null || QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                || QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            return Optional.empty();
        }
        if (!text.isEmpty() && "answer".equals(chunkDataType(chunk.getData()))) {
            return Optional.empty();
        }
        String content = extractText(chunk.getData());
        if (content.isEmpty()) {
            return Optional.empty();
        }
        text.append(content);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.delta");
        payload.put("content", content);
        return Optional.of(payload);
    }

    private Optional<Map<String, Object>> usageEvent(Object data) {
        if (!(data instanceof Map<?, ?> outer)) {
            return Optional.empty();
        }
        Map<?, ?> payload = outer.get("payload") instanceof Map<?, ?> nested ? nested : outer;
        if (EVENT_CONTEXT_USAGE.equals(text(outer.get("type")))) {
            int used = integer(first(payload, "tokens_used", "input_tokens", "total_tokens"), 0);
            int maximum = contextMax;
            boolean isEstimated = Boolean.TRUE.equals(payload.get("estimated"));
            return emitUsage(used, maximum, isEstimated, text(first(payload, "model", "model_name")));
        }
        Object metadata = first(payload, "usage_metadata", "usageMetadata", "usage");
        int used;
        String usageModel = "";
        if (metadata instanceof UsageMetadata usage) {
            used = usage.getInputTokens() > 0 ? usage.getInputTokens() : usage.getTotalTokens();
            usageModel = text(usage.getModelName());
        } else if (metadata instanceof Map<?, ?> usage) {
            used = integer(first(usage, "input_tokens", "inputTokens", "prompt_tokens", "promptTokens"), 0);
            if (used <= 0) {
                used = integer(first(usage, "total_tokens", "totalTokens"), 0);
            }
            usageModel = text(first(usage, "model_name", "model"));
        } else {
            return Optional.empty();
        }
        return emitUsage(used, contextMax, false, usageModel);
    }

    private Optional<Map<String, Object>> emitUsage(int used, int maximum, boolean isEstimated, String usageModel) {
        if (used <= 0 || sameUsage(used, maximum, isEstimated)) {
            return Optional.empty();
        }
        lastUsageTokens = used;
        lastUsageMaximum = maximum;
        isLastUsageEstimated = isEstimated;
        isActualUsageSeen |= !isEstimated;
        return Optional.of(contextUsage(used, maximum, isEstimated,
                usageModel.isBlank() ? modelName : usageModel));
    }

    private boolean sameUsage(int used, int maximum, boolean isEstimated) {
        return lastUsageTokens == used && lastUsageMaximum == maximum && isLastUsageEstimated == isEstimated;
    }

    private static Map<String, Object> contextUsage(int used, int maximum, boolean isEstimated, String model) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", EVENT_CONTEXT_USAGE);
        event.put("tokens_used", used);
        event.put("context_max", maximum);
        event.put("rate", maximum > 0 ? Math.min(100D, (double) used / maximum * 100D) : 0D);
        event.put("context_max_known", maximum > 0);
        event.put("estimated", isEstimated);
        event.put("source", isEstimated ? "local_estimate" : "provider");
        if (!model.isBlank()) {
            event.put("model", model);
        }
        event.put("updated_at", Instant.now().toString());
        return event;
    }

    /**
     * Extract text from the String and Map chunk forms the orchestrator delivers.
     *
     * @param data the chunk delivered by the orchestrator, in its String or Map form
     * @return the text carried by the chunk, or an empty string when it carries none
     */
    public static String extractText(Object data) {
        if (data instanceof String value) {
            return value;
        }
        if (data instanceof Map<?, ?> map) {
            String type = string(map.get("type"));
            if (NON_TEXT_CHUNK_TYPES.contains(type)) {
                return "";
            }
            String direct = firstText(map, "content", "text", "delta");
            if (!direct.isEmpty()) {
                return direct;
            }
            Object payload = map.get("payload");
            if (payload instanceof Map<?, ?> payloadMap) {
                String nested = firstText(payloadMap, "content", "text", "delta");
                if (!nested.isEmpty()) {
                    return nested;
                }
                return extractOutput(payloadMap.get("output"));
            }
            return extractOutput(map.get("output"));
        }
        return "";
    }

    private static String firstText(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value instanceof String candidate && !candidate.isEmpty()) {
                return candidate;
            }
        }
        return "";
    }

    private static String extractOutput(Object output) {
        if (output instanceof String value) {
            return value;
        }
        if (output instanceof Map<?, ?> map) {
            String direct = firstText(map, "content", "text", "delta");
            return direct.isEmpty() ? extractOutput(map.get("output")) : direct;
        }
        return "";
    }

    private static String extractReasoning(Object data) {
        if (!(data instanceof Map<?, ?> map)) {
            return "";
        }
        Object payload = map.get("payload");
        if (payload instanceof Map<?, ?> payloadMap) {
            String nested = firstText(payloadMap, "content", "text", "reasoning_content", "reasoning");
            if (!nested.isEmpty()) {
                return nested;
            }
            return extractOutput(payloadMap.get("output"));
        }
        return firstText(map, "content", "text", "reasoning_content", "reasoning");
    }

    private List<Map<String, Object>> toolCallEvents(Object data) {
        if (!(data instanceof Map<?, ?> outer) || !(outer.get("payload") instanceof Map<?, ?> payload)
                || !(payload.get("tool_calls") instanceof List<?> calls)) {
            return List.of();
        }
        List<Map<String, Object>> events = new ArrayList<>();
        for (int position = 0; position < calls.size(); position++) {
            ToolCallPart part = toolCallPart(calls.get(position), position);
            if (part == null) {
                continue;
            }
            PendingToolCall pending = pendingToolCalls.computeIfAbsent(part.index(), ignored -> new PendingToolCall());
            if (!part.id().isBlank() && !pending.id.isBlank() && !part.id().equals(pending.id)) {
                pending = new PendingToolCall();
                pendingToolCalls.put(part.index(), pending);
            }
            pending.merge(part);
            if (!pending.complete() || emittedToolCallIds.contains(pending.id)) {
                continue;
            }
            emittedToolCallIds.add(pending.id);
            Map<String, Object> toolCall = new LinkedHashMap<>();
            toolCall.put("id", pending.id);
            // Clients of the Python kernel read this name.
            toolCall.put("tool_call_id", pending.id);
            toolCall.put("name", pending.name);
            toolCall.put("arguments", SensitiveDataFilter.sanitize(pending.arguments.toString()));
            toolCall.put("type", pending.type.isBlank() ? "function" : pending.type);
            if (calls.get(position) instanceof Map<?, ?> call && call.get("display_name") != null) {
                toolCall.put("display_name", SensitiveDataFilter.sanitize(text(call.get("display_name"))));
            }
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.tool_call");
            event.put("tool_call", toolCall);
            event.put("tool_name", pending.name);
            event.put("tool_call_id", pending.id);
            event.put("timestamp", now());
            events.add(event);
        }
        return events;
    }

    private static ToolCallPart toolCallPart(Object value, int position) {
        if (value instanceof ToolCall call) {
            return new ToolCallPart(call.getIndex() == null ? position : call.getIndex(), text(call.getId()),
                    text(call.getType()), text(call.getName()), text(call.getArguments()));
        }
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Object functionValue = map.get("function");
        Map<?, ?> function = functionValue instanceof Map<?, ?> functionMap ? functionMap : map;
        return new ToolCallPart(integer(map.get("index"), position), text(first(map, "id", "tool_call_id")),
                text(map.get("type")), text(function.get("name")), display(function.get("arguments")));
    }

    private static Map<String, Object> toolResultEvent(Object data) {
        if (!(data instanceof Map<?, ?> outer) || !(outer.get("payload") instanceof Map<?, ?> payload)) {
            return Map.of();
        }
        String toolName = text(first(payload, "tool_name", "name"));
        String toolCallId = text(first(payload, "tool_call_id", "toolCallId", "id"));
        Object content = SensitiveDataFilter.sanitizeValue(first(payload, "raw_output", "content", "result", "output"));
        if (toolName.isBlank() && toolCallId.isBlank() && content == null) {
            return Map.of();
        }
        boolean isSuccess = !Boolean.FALSE.equals(payload.get("success"))
                && !Boolean.TRUE.equals(payload.get("is_error"));
        if (content instanceof Map<?, ?> contentMap && contentMap.get("success") instanceof Boolean isSuccessFlag) {
            isSuccess = isSuccess && isSuccessFlag;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.tool_result");
        event.put("tool_name", toolName.isBlank() ? "unknown" : toolName);
        if (!toolCallId.isBlank()) {
            event.put("tool_call_id", toolCallId);
        }
        event.put("result", display(content));
        event.put("raw_output", content);
        event.put("success", isSuccess);
        event.put("timestamp", now());
        return event;
    }

    private Map<String, Object> fileEvent(Map<String, Object> result) {
        if (deliverySessionId.isBlank() || !"send_file_to_user".equals(result.get("tool_name"))
                || !Boolean.TRUE.equals(result.get("success"))
                || text(result.get("tool_call_id")).isBlank()) {
            return Map.of();
        }
        Object output = result.get("raw_output");
        if (output instanceof String json) {
            try {
                output = JSON.readValue(json, Map.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
                return Map.of();
            }
        }
        if (!(output instanceof Map<?, ?> prepared) || !Boolean.TRUE.equals(prepared.get("success"))
                || !(prepared.get("files") instanceof List<?> candidates) || candidates.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> files = new ArrayList<>();
        for (Object candidate : candidates) {
            if (!(candidate instanceof Map<?, ?> descriptor) || !(descriptor.get("path") instanceof String path)
                    || !(descriptor.get("name") instanceof String name) || path.isBlank() || name.isBlank()) {
                return Map.of();
            }
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("path", path);
            file.put("name", name);
            file.put("size", descriptor.get("size"));
            file.put("mime_type", descriptor.get("mime_type"));
            file.put("download_url", "/file-api/download?session_id="
                    + URLEncoder.encode(deliverySessionId, StandardCharsets.UTF_8)
                    + "&path=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
            addDownloadToken(file, path);
            files.add(file);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "chat.file");
        event.put("files", files);
        event.put("timestamp", now());
        event.put("tool_call_id", result.get("tool_call_id"));
        return event;
    }

    /**
     * Leaves the descriptor as it is when no token can be issued for the file.
     *
     * @param descriptor the file descriptor that receives the token
     * @param path the path of the file the descriptor refers to
     */
    private void addDownloadToken(Map<String, Object> descriptor, String path) {
        if (fileDownloadTokens == null) {
            return;
        }
        Path file;
        try {
            file = Path.of(path);
            // The tool checked the size, but the file may have grown since, and this thread streams the answer.
            if (Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size()
                    > SendFileToolkit.MAX_FILE_BYTES) {
                return;
            }
        } catch (InvalidPathException | IOException unavailable) {
            return;
        }
        fileDownloadTokens.issue(file, deliverySessionId).ifPresent(token -> {
            descriptor.put("download_url", "/file-api/download?token="
                    + URLEncoder.encode(token, StandardCharsets.UTF_8));
            descriptor.put("download_token", token);
            descriptor.put("is_skill_package", SkillPackageFiles.isSkillPackage(file));
        });
    }

    private void rememberToolEvent(Map<String, Object> event) {
        toolEvents.add(new LinkedHashMap<>(event));
    }

    private static Map<String, Object> railPayload(Object data, String key) {
        if (!(data instanceof Map<?, ?> outer)) {
            return Map.of();
        }
        Map<?, ?> payload = outer.get("payload") instanceof Map<?, ?> nested ? nested : outer;
        Map<?, ?> source = payload.get(key) instanceof Map<?, ?> nested ? nested : payload;
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((name, value) -> result.put(String.valueOf(name), SensitiveDataFilter.sanitizeValue(value)));
        return result;
    }

    private static Object first(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            if (map.containsKey(key) && map.get(key) != null) {
                return map.get(key);
            }
        }
        return null;
    }

    private static String display(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return String.valueOf(value);
        }
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean completeJson(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        try {
            return JSON.readTree(value) != null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return false;
        }
    }

    private record ToolCallPart(int index, String id, String type, String name, String arguments) {
    }

    private static final class PendingToolCall {
        private String id = "";

        private String type = "";

        private String name = "";

        private final StringBuilder arguments = new StringBuilder();

        private void merge(ToolCallPart part) {
            if (!part.id().isBlank()) {
                id = part.id();
            }
            if (!part.type().isBlank()) {
                type = part.type();
            }
            if (!part.name().isBlank()) {
                name = part.name();
            }
            if (!part.arguments().isEmpty()) {
                String current = arguments.toString();
                if (part.arguments().startsWith(current)) {
                    arguments.setLength(0);
                    arguments.append(part.arguments());
                } else {
                    arguments.append(part.arguments());
                }
            }
        }

        private boolean complete() {
            return !id.isBlank() && !name.isBlank() && completeJson(arguments.toString());
        }
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String text(Object value) {
        return string(value).strip();
    }

    private static String chunkDataType(Object data) {
        return data instanceof Map<?, ?> map ? string(map.get("type")) : "";
    }

    private static double now() {
        return Instant.now().toEpochMilli();
    }
}
