/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryMessage;
import com.openjiuwen.service.adapters.common.memory.MemoryRecord;
import com.openjiuwen.service.adapters.common.memory.MemoryScope;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;

/**
 * Bridges runtime {@link MemoryStore} into core {@link MemoryProvider} lifecycle hooks.
 *
 * <p>Core owns the timing of prefetch/writeback. Runtime owns the governed memory service
 * implementation. This adapter maps core prefetch to {@link MemoryStore#search(MemorySearchRequest)}
 * and core turn sync to {@link MemoryStore#add(MemoryAddRequest)}.
 *
 * @since 0.1.0
 */
public class MemoryStoreMemoryProvider extends MemoryProvider {
    private static final int DEFAULT_PREFETCH_TOP_K = 5;
    private static final String TOOL_SEARCH = "memory_search";
    private static final String TOOL_ADD = "memory_add";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final MemoryStore memoryStore;

    private final MiddlewareProperties.Memory memory;
    private final java.util.function.Function<TenantMemoryOptions, MemoryStore> tenantStoreResolver;
    private final boolean shouldRequireTrustedTenantScope;

    private volatile boolean hasInitialized;

    /**
     * Creates a memory provider bridge.
     *
     * @param memoryStore runtime memory store
     * @param memory      memory middleware configuration
     */
    public MemoryStoreMemoryProvider(MemoryStore memoryStore, MiddlewareProperties.Memory memory) {
        this(memoryStore, memory, null, false);
    }

    /**
     * Creates a provider that resolves a tenant-scoped store for each request.
     * The resolver is invoked only with a trusted context attached by the
     * server; a request without one keeps the configured default store.
     *
     * @param memoryStore runtime memory store
     * @param memory memory middleware configuration
     * @param tenantStoreResolver resolver for a trusted tenant scope
     */
    public MemoryStoreMemoryProvider(
            MemoryStore memoryStore,
            MiddlewareProperties.Memory memory,
            java.util.function.Function<TenantMemoryOptions, MemoryStore> tenantStoreResolver
    ) {
        this(memoryStore, memory, tenantStoreResolver, false);
    }

    /**
     * Creates a provider for an enterprise process. Unlike the personal constructor,
     * an enterprise request must carry the server-checked tenant context; an absent
     * or invalid context is rejected instead of falling back to the shared store.
     *
     * @param memoryStore runtime memory store
     * @param memory memory middleware configuration
     * @param tenantStoreResolver resolver for a trusted tenant scope
     * @param shouldRequireTrustedTenantScope whether an enterprise request requires a trusted scope
     */
    public MemoryStoreMemoryProvider(
            MemoryStore memoryStore,
            MiddlewareProperties.Memory memory,
            java.util.function.Function<TenantMemoryOptions, MemoryStore> tenantStoreResolver,
            boolean shouldRequireTrustedTenantScope
    ) {
        this.memoryStore = memoryStore;
        this.memory = memory != null ? memory : new MiddlewareProperties.Memory();
        this.tenantStoreResolver = tenantStoreResolver;
        this.shouldRequireTrustedTenantScope = shouldRequireTrustedTenantScope;
    }

    @Override
    public String getName() {
        if (memoryStore == null || memoryStore.getProvider() == null || memoryStore.getProvider().isBlank()) {
            return "memory-store";
        }
        return "memory-store-" + memoryStore.getProvider();
    }

    @Override
    public boolean isAvailable() {
        return memoryStore != null && memoryStore.isAvailable()
                || tenantStoreResolver != null;
    }

    @Override
    public CompletableFuture<Void> initialize(Map<String, Object> kwargs) {
        hasInitialized = true;
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public List<Map<String, Object>> getToolSchemas() {
        return toolSchemasForProvider();
    }

    /**
     * Stable, provider-independent tool schemas exposed to the harness.
     *
     * @return memory search/add schemas
     */
    public static List<Map<String, Object>> toolSchemasForProvider() {
        return List.of(searchSchema(), addSchema());
    }

    @Override
    public CompletableFuture<String> handleToolCall(String toolName, Map<String, Object> args) {
        Map<String, Object> result = memoryTool(toolName, args == null ? Map.of() : args);
        return CompletableFuture.completedFuture(toJson(result));
    }

    /**
     * Executes a generic memory tool using the request metadata as the sole
     * source of tenant identity. This helper is shared by the provider's
     * callback path and the server lifecycle port.
     *
     * @param toolName generic tool name
     * @param args     model arguments
     * @param kwargs   request metadata carrying a checked tenant scope
     * @return JSON-shaped result
     */
    public Map<String, Object> executeTool(String toolName, Map<String, Object> args,
                                           Map<String, Object> kwargs) {
        return memoryTool(toolName, args == null ? Map.of() : args, kwargs);
    }

    @Override
    public CompletableFuture<String> prefetch(String query, Map<String, Object> kwargs) {
        if (!isAvailable() || query == null || query.isBlank()) {
            return CompletableFuture.completedFuture("");
        }
        MemorySearchRequest request = new MemorySearchRequest(resolveScope(kwargs), query, DEFAULT_PREFETCH_TOP_K,
                memory.isRerank(), options("prefetch", kwargs));
        MemoryStore store = storeFor(kwargs);
        if (store == null || !store.isAvailable()) {
            return CompletableFuture.completedFuture("");
        }
        List<MemoryRecord> records = store.search(request);
        return CompletableFuture.completedFuture(formatPrefetch(applyRelevanceFloor(records)));
    }

    @Override
    public CompletableFuture<Void> syncTurn(String userMsg, String assistantMsg, Map<String, Object> kwargs) {
        if (!isAvailable()) {
            return CompletableFuture.completedFuture(null);
        }
        List<MemoryMessage> messages = new ArrayList<>();
        addMessage(messages, "user", userMsg);
        addMessage(messages, "assistant", assistantMsg);
        if (messages.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Map<String, Object> options = options("sync_turn", kwargs);
        options.put("source_app", "jiuwenswarm");
        if (memory.isInferOnSync()) {
            options.put("infer", true);
        }
        MemoryStore store = storeFor(kwargs);
        if (store == null || !store.isAvailable()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Memory store is not available for this request"));
        }
        store.add(new MemoryAddRequest(resolveScope(kwargs), messages, options));
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public boolean isInitialized() {
        return hasInitialized;
    }

    private String formatPrefetch(List<MemoryRecord> records) {
        if (records == null || records.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (MemoryRecord record : records) {
            if (record != null && record.memory() != null && !record.memory().isBlank()) {
                lines.add("- " + record.memory().trim());
            }
        }
        if (lines.isEmpty()) {
            return "";
        }
        return "## Long-term Memory\n" + String.join("\n", lines);
    }

    /**
     * Drops records below the relevance floors so low-relevance memories are not injected
     * into the prompt — and re-written back by the following turn's sync, which would
     * amplify the noise. Two independent floors apply:
     *
     * <ul>
     *   <li>relative ({@code ratio × top score}): score-scale-free, so it works for any
     *       provider; it trims the tail but by construction always keeps the top hit;</li>
     *   <li>absolute ({@code prefetchMinScore}): score-scale-specific, so it is disabled by
     *       default. It is the only floor that can drop the <em>top</em> hit, which is what
     *       "ask something unrelated to every memory" needs.</li>
     * </ul>
     *
     * <p>Unscored records cannot be judged and are kept; either floor set to {@code 0}
     * disables that floor. Both comparisons run on {@link BigDecimal} per G.TYP.04 (scores
     * are irrelevant to precision here, but the gate forbids floating-point arithmetic).
     *
     * @param records the search results, may be null
     * @return the records at or above the enabled floors, or all records when none carries
     * a score
     */
    private List<MemoryRecord> applyRelevanceFloor(List<MemoryRecord> records) {
        if (records == null || records.isEmpty()) {
            return records;
        }
        Optional<BigDecimal> relativeFloor = relativeFloorOf(records);
        Optional<BigDecimal> absoluteFloor = absoluteFloor();
        if (relativeFloor.isEmpty() && absoluteFloor.isEmpty()) {
            return records;
        }
        List<MemoryRecord> kept = new ArrayList<>();
        for (MemoryRecord record : records) {
            if (isAtOrAboveFloors(record, relativeFloor, absoluteFloor)) {
                kept.add(record);
            }
        }
        return kept;
    }

    /**
     * Resolves the relative floor ({@code ratio × top score}); empty when the ratio is
     * disabled or no record carries a score.
     *
     * @param records the search results
     * @return the relative floor, or an empty Optional when it does not apply
     */
    private Optional<BigDecimal> relativeFloorOf(List<MemoryRecord> records) {
        double ratio = memory.getPrefetchMinScoreRatio();
        if (ratio <= 0) {
            return Optional.empty();
        }
        OptionalDouble topScore = topScoreOf(records);
        return topScore.isEmpty()
                ? Optional.empty()
                : Optional.of(BigDecimal.valueOf(topScore.getAsDouble()).multiply(BigDecimal.valueOf(ratio)));
    }

    /**
     * Resolves the absolute floor; empty when it is disabled.
     *
     * @return the absolute floor, or an empty Optional when it does not apply
     */
    private Optional<BigDecimal> absoluteFloor() {
        double minScore = memory.getPrefetchMinScore();
        return minScore > 0 ? Optional.of(BigDecimal.valueOf(minScore)) : Optional.empty();
    }

    /**
     * Resolves the highest score across the records ({@code empty} when none carries one).
     *
     * @param records the search results
     * @return the top score, or an empty OptionalDouble when no record is scored
     */
    private static OptionalDouble topScoreOf(List<MemoryRecord> records) {
        OptionalDouble topScore = OptionalDouble.empty();
        for (MemoryRecord record : records) {
            if (record == null) {
                continue;
            }
            OptionalDouble score = scoreOf(record);
            if (score.isPresent() && (topScore.isEmpty() || score.getAsDouble() > topScore.getAsDouble())) {
                topScore = score;
            }
        }
        return topScore;
    }

    private static boolean isAtOrAboveFloors(MemoryRecord record, Optional<BigDecimal> relativeFloor,
                                             Optional<BigDecimal> absoluteFloor) {
        OptionalDouble score = record == null ? OptionalDouble.empty() : scoreOf(record);
        if (score.isEmpty()) {
            return true;
        }
        BigDecimal value = BigDecimal.valueOf(score.getAsDouble());
        return isAtOrAbove(relativeFloor, value) && isAtOrAbove(absoluteFloor, value);
    }

    /**
     * Checks one floor, treating an absent floor as "no constraint".
     *
     * @param floor the floor, empty when it does not apply
     * @param value the record's score
     * @return true when the value passes the floor or the floor is absent
     */
    private static boolean isAtOrAbove(Optional<BigDecimal> floor, BigDecimal value) {
        if (floor.isEmpty()) {
            return true;
        }
        return value.compareTo(floor.get()) >= 0;
    }

    /**
     * Resolves a record's relevance score across provider shapes: the modeled
     * {@code metadata} map first, falling back to the raw provider record — mem0
     * reports the score only at the raw top level, while jiuwen/jiuwen2 mirror it
     * into metadata. Returns {@code empty} when neither carries a numeric score.
     *
     * @param record the search result
     * @return the score, or an empty OptionalDouble when the record is unscored
     */
    private static OptionalDouble scoreOf(MemoryRecord record) {
        Object score = record.metadata() != null ? record.metadata().get("score") : null;
        if (!(score instanceof Number)) {
            score = record.raw() != null ? record.raw().get("score") : null;
        }
        return score instanceof Number number ? OptionalDouble.of(number.doubleValue()) : OptionalDouble.empty();
    }

    private MemoryScope resolveScope(Map<String, Object> kwargs) {
        MemoryScope fallback = new MemoryScope(
                firstText(kwargs, "", "user_id", "userId"),
                firstText(kwargs, "", "agent_id", "agentId"),
                firstText(kwargs, "", "session_id", "sessionId"),
                firstText(kwargs, "", "scope_id", "scopeId", "space_id", "spaceId"));
        Optional<TenantMemoryOptions> trusted = MemoryRequestContext.resolve(kwargs);
        return MemoryRequestContext.toMemoryScope(trusted, fallback);
    }

    private MemoryStore storeFor(Map<String, Object> kwargs) {
        Optional<TenantMemoryOptions> trusted = MemoryRequestContext.resolve(kwargs);
        if (trusted.isPresent() && tenantStoreResolver != null) {
            MemoryStore resolved = tenantStoreResolver.apply(trusted.get());
            if (resolved != null) {
                return resolved;
            }
        }
        if (shouldRequireTrustedTenantScope) {
            throw new IllegalStateException(
                    "Enterprise memory request requires a valid trusted tenant scope");
        }
        return memoryStore;
    }

    private Map<String, Object> options(String source, Map<String, Object> kwargs) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("source", source);
        copyIfPresent(options, kwargs, "conversation_id");
        copyIfPresent(options, kwargs, "tenant_id");
        return options;
    }

    private void copyIfPresent(Map<String, Object> target, Map<String, Object> source, String key) {
        if (source != null && source.get(key) != null && !String.valueOf(source.get(key)).isBlank()) {
            target.put(key, source.get(key));
        }
    }

    private String firstText(Map<String, Object> kwargs, String defaultValue, String... keys) {
        if (kwargs != null) {
            for (String key : keys) {
                Object value = kwargs.get(key);
                if (value != null && !String.valueOf(value).isBlank()) {
                    return String.valueOf(value).trim();
                }
            }
        }
        return defaultValue != null ? defaultValue.trim() : "";
    }

    private void addMessage(List<MemoryMessage> messages, String role, String content) {
        if (content != null && !content.isBlank()) {
            messages.add(new MemoryMessage(role, content));
        }
    }

    private Map<String, Object> memoryTool(String toolName, Map<String, Object> args) {
        return memoryTool(toolName, args, Map.of());
    }

    private Map<String, Object> memoryTool(String toolName, Map<String, Object> args,
                                           Map<String, Object> kwargs) {
        try {
            if (TOOL_SEARCH.equals(toolName)) {
                String query = required(args, "query");
                int topK = topK(args.get("top_k"), 10);
                MemorySearchRequest request = new MemorySearchRequest(
                        resolveScope(kwargs), query, topK, memory.isRerank(), options("tool_search", kwargs));
                MemoryStore store = storeFor(kwargs);
                if (store == null || !store.isAvailable()) {
                    throw new IllegalStateException("Memory store is not available for this request");
                }
                List<MemoryRecord> records = store.search(request);
                List<Map<String, Object>> rows = records.stream().map(record -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    if (record.memoryId() != null && !record.memoryId().isBlank()) {
                        row.put("memory_id", record.memoryId());
                    }
                    row.put("memory", record.memory() == null ? "" : record.memory());
                    if (record.metadata() != null) {
                        row.putAll(record.metadata());
                    }
                    return row;
                }).toList();
                return Map.of("success", true, "data", Map.of("results", rows, "count", rows.size()));
            }
            if (TOOL_ADD.equals(toolName)) {
                String content = required(args, "content");
                MemoryStore store = storeFor(kwargs);
                if (store == null || !store.isAvailable()) {
                    throw new IllegalStateException("Memory store is not available for this request");
                }
                // Explicit tool writes always direct-store. They must not rely
                // on an LLM extraction path that may be unavailable in lite.
                Map<String, Object> addOptions = options("tool_add", kwargs);
                addOptions.put("source_app", "jiuwenswarm");
                // Explicit tool writes are direct-store writes. In lite and
                // mock-LLM deployments the server-side extractor may be absent;
                // infer=true is reserved for automatic sync when configured.
                addOptions.put("infer", false);
                store.add(new MemoryAddRequest(
                        resolveScope(kwargs),
                        List.of(new MemoryMessage("user", content)),
                        addOptions));
                return Map.of("success", true, "data", Map.of("result", "Memory stored."));
            }
            return Map.of("success", false, "error", Map.of(
                    "code", "MEMORY_TOOL_UNKNOWN", "message", "unknown memory tool: " + toolName));
        } catch (IllegalArgumentException | IllegalStateException | ClassCastException error) {
            return Map.of("success", false, "error", Map.of(
                    "code", "MEMORY_TOOL_FAILED",
                    "message", error.getMessage() == null ? "" : error.getMessage()));
        }
    }

    private static String required(Map<String, Object> args, String key) {
        Object value = args.get(key);
        String text = value == null ? "" : String.valueOf(value).strip();
        if (text.isBlank()) {
            throw new IllegalArgumentException("Missing required parameter: " + key);
        }
        return text;
    }

    private static int topK(Object value, int fallback) {
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        int parsed = value instanceof Number number
                ? number.intValue() : Integer.parseInt(String.valueOf(value));
        return Math.max(1, Math.min(50, parsed));
    }

    private static Map<String, Object> searchSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("name", TOOL_SEARCH);
        schema.put("description", "Search durable long-term memories.");
        schema.put("parameters", Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of("type", "string"),
                        "top_k", Map.of("type", "integer", "default", 10)
                ),
                "required", List.of("query")
        ));
        return schema;
    }

    private static Map<String, Object> addSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("name", TOOL_ADD);
        schema.put("description", "Store a durable fact directly in long-term memory.");
        schema.put("parameters", Map.of(
                "type", "object",
                "properties", Map.of("content", Map.of("type", "string")),
                "required", List.of("content")
        ));
        return schema;
    }

    private static String toJson(Map<String, Object> value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return "{\"success\":false,\"error\":{\"code\":\"MEMORY_TOOL_SERIALIZATION_FAILED\"}}";
        }
    }
}
