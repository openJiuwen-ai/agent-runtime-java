/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryDeleteRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryGetRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryRecord;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemoryWriteResult;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryStoreMemoryProviderToolTest {

    @Test
    void exposesSearchAndAddSchemasAndUsesTrustedScopeForToolCalls() {
        RecordingStore store = new RecordingStore();
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(
                store, new MiddlewareProperties.Memory());
        Map<String, Object> metadata = new LinkedHashMap<>();
        MemoryRequestContext.attach(metadata, TenantMemoryOptions.from(
                "org-a", "space-a", "user-a", "agent-a", "session-a"));

        Map<String, Object> search = provider.executeTool(
                "memory_search", Map.of("query", "coffee", "top_k", 3), metadata);
        Map<String, Object> add = provider.executeTool(
                "memory_add", Map.of("content", "likes coffee"), metadata);

        assertThat(provider.getToolSchemas()).extracting(schema -> schema.get("name"))
                .containsExactly("memory_search", "memory_add");
        assertThat(search.get("success")).isEqualTo(true);
        assertThat(add.get("success")).isEqualTo(true);
        assertThat(store.searchRequests).singleElement().satisfies(request -> {
            assertThat(request.scope().userId()).isEqualTo("user-a");
            assertThat(request.scope().agentId()).isEqualTo("agent-a");
            assertThat(request.scope().sessionId()).isEqualTo("session-a");
            assertThat(request.scope().scopeId()).isEqualTo("space-a");
        });
        assertThat(store.addRequests).singleElement().satisfies(request -> {
            assertThat(request.scope().userId()).isEqualTo("user-a");
            assertThat(request.options()).containsEntry("source_app", "jiuwenswarm");
            assertThat(request.options()).containsEntry("infer", false);
            assertThat(request.messages()).singleElement()
                    .extracting("content").isEqualTo("likes coffee");
        });
    }

    @Test
    void enterpriseProviderResolvesTenantStoreFromTheServerCarrier() {
        RecordingStore personal = new RecordingStore();
        RecordingStore tenant = new RecordingStore();
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(
                personal,
                new MiddlewareProperties.Memory(),
                options -> tenant,
                true);
        Map<String, Object> carrier = MemoryRequestContext.carrier(
                TenantMemoryOptions.from("org-a", "space-a", "user-a", "agent-a", "session-a"));

        Map<String, Object> search = provider.executeTool(
                "memory_search", Map.of("query", "coffee"), carrier);

        assertThat(search.get("success")).isEqualTo(true);
        assertThat(tenant.searchRequests).singleElement();
        assertThat(personal.searchRequests).isEmpty();
    }

    private static final class RecordingStore implements MemoryStore {
        private final List<MemorySearchRequest> searchRequests = new ArrayList<>();
        private final List<MemoryAddRequest> addRequests = new ArrayList<>();

        @Override
        public String getProvider() {
            return "recording";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public MemoryWriteResult add(MemoryAddRequest request) {
            addRequests.add(request);
            return new MemoryWriteResult(
                    List.of(new MemoryRecord("m-1", "likes coffee", Map.of(), Map.of())), Map.of());
        }

        @Override
        public List<MemoryRecord> search(MemorySearchRequest request) {
            searchRequests.add(request);
            return List.of(new MemoryRecord("m-1", "coffee", Map.of(), Map.of()));
        }

        @Override
        public Optional<MemoryRecord> get(MemoryGetRequest request) {
            return Optional.empty();
        }

        @Override
        public void delete(MemoryDeleteRequest request) {
        }
    }
}
