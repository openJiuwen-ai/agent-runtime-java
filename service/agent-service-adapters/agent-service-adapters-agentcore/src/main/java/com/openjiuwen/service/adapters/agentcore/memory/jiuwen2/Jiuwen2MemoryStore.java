/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory.jiuwen2;

import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryDeleteRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryGetRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryMessage;
import com.openjiuwen.service.adapters.common.memory.MemoryRecord;
import com.openjiuwen.service.adapters.common.memory.MemoryScope;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;
import com.openjiuwen.service.adapters.common.memory.MemorySearchObserver;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemoryWriteResult;
import com.openjiuwen.service.adapters.common.memory.ObservedMemoryStore;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link MemoryStore} implementation backed by the agent-memory 2.0 API.
 *
 * <p>API mapping (verified against agent-memory 0.2.0 beta1):
 * <ul>
 *   <li>{@code add} → {@code POST /v1/add} — the turn's messages are merged into a
 *       single content with {@code [user]}/{@code [assistant]} markers (turn-level
 *       ingestion, mirroring the mem0 best practice); the {@code infer} add option maps
 *       to {@code system_metadata["infer"]="true"} — the 2.0 derive-path trigger that
 *       routes the turn through extraction/supersede instead of direct store</li>
 *   <li>{@code search} → {@code POST /v1/search} with explicit {@code disclosure=l2}
 *       (the 2.0 default l0 returns abstracts only)</li>
 *   <li>{@code get} → {@code POST /v1/get}; 404 maps to empty</li>
 *   <li>{@code delete} → {@code POST /v1/delete} by unit id</li>
 * </ul>
 *
 * <p>Scope mapping: 2.0 authorizes the target scope against the caller identity, so
 * an explicitly attached {@link TenantMemoryOptions} is used for the target
 * scope. Requests without that server-checked context fall back to the static
 * configuration ({@code scope-org}/{@code scope-user}) for personal or explicitly
 * unbound callers. Business dimensions that cannot be represented on the
 * five-dimension scope are preserved in {@code user_metadata}.
 *
 * @since 0.1.0
 */
public class Jiuwen2MemoryStore implements MemoryStore, MemorySearchObserver.Transport {
    private static final String PROVIDER = "jiuwen2";
    private static final int DEFAULT_TOP_K = 10;
    private static final int MAX_TOP_K = 50;

    private final String apiKey;
    private final String baseUrl;
    private final String scopeOrg;
    private final String scopeUser;
    private final Map<String, Object> requestScopeOverride;
    private final Jiuwen2MemoryApi api;

    public Jiuwen2MemoryStore(String apiKey, MiddlewareProperties.Memory memory, Jiuwen2MemoryApi api) {
        MiddlewareProperties.Memory config = memory != null ? memory : new MiddlewareProperties.Memory();
        this.apiKey = apiKey != null ? apiKey : "";
        this.baseUrl = config.getEndpoint();
        this.scopeOrg = config.getScopeOrg();
        this.scopeUser = config.getScopeUser();
        this.requestScopeOverride = Map.of();
        this.api = api != null ? api
                : new Jiuwen2MemoryApi(config.getEndpoint(), config, this.apiKey);
    }

    /**
     * Creates a tenant-scoped store whose API client is shared with the other
     * entries of the same pool.
     *
     * @param apiKey decrypted memory API key
     * @param memory middleware memory configuration
     * @param api shared memory API transport
     * @param requestScopeOverride fixed request scope for this store
     */
    public Jiuwen2MemoryStore(
            String apiKey,
            MiddlewareProperties.Memory memory,
            Jiuwen2MemoryApi api,
            Map<String, Object> requestScopeOverride
    ) {
        MiddlewareProperties.Memory config = memory != null ? memory : new MiddlewareProperties.Memory();
        this.apiKey = apiKey != null ? apiKey : "";
        this.baseUrl = config.getEndpoint();
        this.scopeOrg = config.getScopeOrg();
        this.scopeUser = config.getScopeUser();
        this.requestScopeOverride = requestScopeOverride == null ? Map.of() : Map.copyOf(requestScopeOverride);
        this.api = api != null ? api
                : new Jiuwen2MemoryApi(config.getEndpoint(), config, this.apiKey);
    }

    /**
     * Exposes the immutable request scope to the pool and lifecycle tests.
     *
     * @param requestScope incoming memory scope
     * @return effective immutable request scope
     */
    public Map<String, Object> effectiveRequestScope(MemoryScope requestScope) {
        return requestScope(requestScope);
    }

    @Override
    public String getProvider() {
        return PROVIDER;
    }

    @Override
    public boolean isAvailable() {
        return !apiKey.isBlank();
    }

    @Override
    public MemoryWriteResult add(MemoryAddRequest request) {
        ensureAvailable();
        MemoryAddRequest normalized = request != null
                ? request
                : new MemoryAddRequest(MemoryScope.empty(), List.of(), Map.of());
        String content = mergeTurnContent(normalized.messages());
        if (content.isBlank()) {
            throw new IllegalArgumentException("memory add messages must not be empty");
        }
        MemoryScope scope = normalized.scope();
        Map<String, Object> responseScope = requestScope(scope);
        Map<String, Object> userMetadata = businessMetadata(scope);
        List<Map<String, Object>> units = api.add(baseUrl, content, responseScope, userMetadata,
                inferSystemMetadata(normalized.options()));
        return new MemoryWriteResult(toRecords(units, "id"), Map.of());
    }

    @Override
    public List<MemoryRecord> search(MemorySearchRequest request) {
        return searchInternal(request, null);
    }

    @Override
    public List<MemoryRecord> search(MemorySearchRequest request, MemorySearchObserver.Call call) {
        return getClass() == Jiuwen2MemoryStore.class
                ? searchInternal(request, ObservedMemoryStore.protect(call)) : search(request);
    }

    private List<MemoryRecord> searchInternal(MemorySearchRequest request, MemorySearchObserver.Call call) {
        ensureAvailable();
        MemorySearchRequest normalized = request != null
                ? request
                : new MemorySearchRequest(MemoryScope.empty(), "", 0, null, Map.of());
        if (normalized.query().isBlank()) {
            if (call != null) {
                call.skipped();
            }
            return List.of();
        }
        int topK = normalizeTopK(normalized.topK());
        if (call != null) {
            call.effectiveTopK(topK);
        }
        Map<String, Object> scope = requestScope(normalized.scope());
        List<Map<String, Object>> items = call == null || api.getClass() != Jiuwen2MemoryApi.class
                ? api.search(baseUrl, normalized.query(), scope, topK)
                : api.search(baseUrl, normalized.query(), scope, topK, call);
        return toRecords(items, "unit_id");
    }

    @Override
    public Optional<MemoryRecord> get(MemoryGetRequest request) {
        ensureAvailable();
        MemoryGetRequest normalized = request != null ? request : new MemoryGetRequest(MemoryScope.empty(), "");
        if (normalized.memoryId().isBlank()) {
            return Optional.empty();
        }
        return api.get(baseUrl, normalized.memoryId(), requestScope(normalized.scope()))
                .map(unit -> toRecord(unit, "id"));
    }

    @Override
    public void delete(MemoryDeleteRequest request) {
        ensureAvailable();
        if (request == null || request.memoryId().isBlank()) {
            throw new IllegalArgumentException("memory_id must not be blank");
        }
        api.delete(baseUrl, request.memoryId(), requestScope(request.scope()));
    }

    // --- Private helpers ---

    private void ensureAvailable() {
        if (!isAvailable()) {
            throw new IllegalStateException("Jiuwen2 Memory Store is not available: API key is blank");
        }
    }

    /**
     * Builds the 2.0 request scope. A server-checked tenant override wins over
     * the static personal configuration; only the session axis is refreshed from
     * each store call. Without an override, the legacy configuration remains the
     * personal fallback.
     *
     * @param requestScope the request scope carrying the business session id
     * @return the 2.0 request scope map (org/space/user/agent/session)
     */
    private Map<String, Object> requestScope(MemoryScope requestScope) {
        if (!requestScopeOverride.isEmpty()) {
            Map<String, Object> effective = new LinkedHashMap<>(requestScopeOverride);
            if (requestScope != null && !requestScope.sessionId().isBlank()) {
                effective.put("session", requestScope.sessionId());
            }
            return effective;
        }
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("org", scopeOrg);
        scope.put("space", "");
        scope.put("user", scopeUser);
        scope.put("agent", "");
        scope.put("session", requestScope != null ? requestScope.sessionId() : "");
        return scope;
    }

    /**
     * Preserves the business scope dimensions that cannot be expressed on the 2.0
     * scope (which is identity-bound) as user metadata on the stored unit.
     *
     * @param requestScope the business scope to preserve
     * @return the user metadata map carrying the business dimensions
     */
    private Map<String, Object> businessMetadata(MemoryScope requestScope) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (requestScope == null) {
            return metadata;
        }
        putIfPresent(metadata, "biz_user_id", requestScope.userId());
        putIfPresent(metadata, "biz_agent_id", requestScope.agentId());
        putIfPresent(metadata, "biz_scope_id", requestScope.scopeId());
        return metadata;
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    /**
     * Maps the {@code infer} add option onto the 2.0 derive trigger. The 2.0 write path
     * only treats the string {@code "true"} as truthy ({@code _truthy_metadata}), so the
     * boolean option is forwarded as that literal; absent/false options yield an empty
     * map and omit the field entirely, keeping the direct-store path. Mirrors the mem0
     * provider's option parsing.
     *
     * @param options the provider-specific add options, may be null
     * @return {@code {infer: "true"}} when infer is requested, empty otherwise
     */
    private static Map<String, Object> inferSystemMetadata(Map<String, Object> options) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        Object inferOption = options != null ? options.get("infer") : null;
        boolean shouldInfer = inferOption != null && Boolean.parseBoolean(String.valueOf(inferOption));
        if (shouldInfer) {
            metadata.put("infer", "true");
        }
        Object sourceApp = options != null ? options.get("source_app") : null;
        String source = sourceApp == null ? "" : String.valueOf(sourceApp).strip();
        if (!source.isEmpty()) {
            metadata.put("source_app", source);
        }
        return metadata.isEmpty() ? Map.of() : Map.copyOf(metadata);
    }

    /**
     * Merges the turn's messages into a single content with role markers, matching the
     * turn-level ingestion the 2.0 single-content {@code add} contract expects.
     *
     * <p>Role markers only disambiguate a multi-message turn; a single-message add (for
     * example the {@code memory_add} tool) keeps the text verbatim, so stored content is
     * not prefixed with a meaningless {@code [user]} tag that would otherwise be embedded
     * and re-injected into later prompts.
     *
     * @param messages the turn's messages, may be null
     * @return the merged content with role markers for multi-message turns, blank when no
     * message carries text
     */
    private String mergeTurnContent(List<MemoryMessage> messages) {
        if (messages == null) {
            return "";
        }
        List<MemoryMessage> present = new ArrayList<>();
        for (MemoryMessage msg : messages) {
            if (msg != null && !msg.content().isBlank()) {
                present.add(msg);
            }
        }
        boolean shouldMarkRole = present.size() > 1;
        StringBuilder content = new StringBuilder();
        for (MemoryMessage msg : present) {
            if (content.length() > 0) {
                content.append('\n');
            }
            if (shouldMarkRole) {
                content.append('[').append(msg.role().isBlank() ? "user" : msg.role()).append("] ");
            }
            content.append(msg.content());
        }
        return content.toString();
    }

    private int normalizeTopK(int topK) {
        if (topK <= 0) {
            return DEFAULT_TOP_K;
        }
        return Math.min(topK, MAX_TOP_K);
    }

    /**
     * Maps raw response entries to records. The id field differs by endpoint:
     * memory units ({@code add}/{@code get}) carry {@code id}, search items carry
     * {@code unit_id}.
     *
     * @param raws    the raw response entries
     * @param idField the response field carrying the record id
     * @return the mapped records, empty when the response carries no entries
     */
    private List<MemoryRecord> toRecords(List<Map<String, Object>> raws, String idField) {
        List<MemoryRecord> records = new ArrayList<>();
        if (raws == null) {
            return records;
        }
        for (Map<String, Object> raw : raws) {
            records.add(toRecord(raw, idField));
        }
        return records;
    }

    private MemoryRecord toRecord(Map<String, Object> raw, String idField) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        Object score = raw.get("score");
        if (score != null) {
            metadata.put("score", score);
        }
        Object level = raw.get("level");
        if (level != null) {
            metadata.put("level", level);
        }
        Object tier = raw.get("tier");
        if (tier != null) {
            metadata.put("tier", tier);
        }
        Object lifecycle = raw.get("lifecycle");
        if (lifecycle != null) {
            metadata.put("lifecycle", lifecycle);
        }
        String memoryId = stringValue(raw.get(idField));
        return new MemoryRecord(memoryId, unitContent(raw), metadata, raw);
    }

    /**
     * Resolves the unit text. Search items carry a top-level {@code content}; memory
     * units (add/get) hold the text in {@code segments[].content} and only expose
     * abstract/overview on {@code layers}.
     *
     * @param raw the raw response entry
     * @return the resolved unit text, blank when the entry carries no text
     */
    private static String unitContent(Map<String, Object> raw) {
        String content = stringValue(raw.get("content"));
        if (content.isBlank()) {
            content = joinedSegmentContent(raw.get("segments"));
        }
        if (content.isBlank()) {
            content = stringValue(raw.get("overview"));
        }
        if (content.isBlank()) {
            content = stringValue(raw.get("abstract"));
        }
        return content;
    }

    /**
     * Joins the non-blank {@code segments[].content} values with newlines.
     *
     * @param segments the raw segments value of a memory unit
     * @return the joined segment text, blank when the unit has no segments
     */
    private static String joinedSegmentContent(Object segments) {
        if (!(segments instanceof List<?> list)) {
            return "";
        }
        StringBuilder joined = new StringBuilder();
        for (Object item : list) {
            appendSegment(joined, item);
        }
        return joined.toString();
    }

    /**
     * Appends one segment's text, skipping blank ones and joining with newlines.
     *
     * @param joined the builder collecting segment texts
     * @param item   the raw segment entry
     */
    private static void appendSegment(StringBuilder joined, Object item) {
        if (!(item instanceof Map<?, ?> segment)) {
            return;
        }
        String text = stringValue(segment.get("content"));
        if (text.isBlank()) {
            return;
        }
        if (joined.length() > 0) {
            joined.append('\n');
        }
        joined.append(text);
    }

    private static String stringValue(Object value) {
        return value != null ? String.valueOf(value) : "";
    }
}
