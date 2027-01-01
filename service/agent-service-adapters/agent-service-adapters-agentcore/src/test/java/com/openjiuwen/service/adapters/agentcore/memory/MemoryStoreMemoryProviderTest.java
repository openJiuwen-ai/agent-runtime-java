/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryDeleteRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryGetRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryRecord;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;
import com.openjiuwen.service.adapters.common.memory.MemorySearchObserver;
import com.openjiuwen.service.adapters.common.memory.ObservedMemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemoryWriteResult;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tests the runtime-to-core memory provider bridge.
 *
 * @since 0.1.0
 */
class MemoryStoreMemoryProviderTest {
    @Test
    void prefetchSearchesMemoryStoreAndFormatsPromptBlock() throws Exception {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "用户喜欢拿铁", Map.of("source", "test"), Map.of("score", 0.9)),
                new MemoryRecord("m-2", "", Map.of(), Map.of())));
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        memory.setRerank(true);

        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        String block = provider.prefetch("饮品偏好", Map.of(
                "user_id", "request-user",
                "scope_id", "space-1",
                "session_id", "session-1")).join();

        assertThat(block)
                .contains("## Long-term Memory")
                .contains("用户喜欢拿铁")
                .doesNotContain("m-2");
        assertThat(store.searchRequests).singleElement().satisfies(request -> {
            assertThat(request.query()).isEqualTo("饮品偏好");
            assertThat(request.topK()).isEqualTo(5);
            assertThat(request.shouldRerank()).isTrue();
            assertThat(request.scope().userId()).isEqualTo("request-user");
            assertThat(request.scope().agentId()).isBlank();
            assertThat(request.scope().scopeId()).isEqualTo("space-1");
            assertThat(request.scope().sessionId()).isEqualTo("session-1");
        });
    }

    @Test
    void syncTurnWritesConversationMessagesToMemoryStore() throws Exception {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of());
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        provider.syncTurn("请记住我喜欢拿铁", "已记住", Map.of("user_id", "request-user")).join();

        assertThat(store.addRequests).singleElement().satisfies(request -> {
            assertThat(request.scope().userId()).isEqualTo("request-user");
            assertThat(request.scope().agentId()).isBlank();
            assertThat(request.messages()).extracting("role").containsExactly("user", "assistant");
            assertThat(request.messages()).extracting("content").containsExactly("请记住我喜欢拿铁", "已记住");
            assertThat(request.options()).containsEntry("source_app", "jiuwenswarm")
                    .containsEntry("infer", true);
        });
    }

    @Test
    void syncTurnCanDisableInferredExtraction() throws Exception {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of());
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        memory.setInferOnSync(false);
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        provider.syncTurn("remember this", "noted", Map.of("user_id", "request-user")).join();

        assertThat(store.addRequests).singleElement()
                .satisfies(request -> assertThat(request.options()).doesNotContainKey("infer"));
    }

    @Test
    void enterpriseProviderFailsClosedWhenTrustedScopeIsMissing() {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "personal store must not be used", Map.of(), Map.of())));
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(
                store, new MiddlewareProperties.Memory(), ignored -> store, true);

        assertThatThrownBy(() -> provider.prefetch("query", Map.of("user_id", "client-supplied")).join())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("trusted tenant scope");
        assertThat(store.searchRequests).isEmpty();
    }

    @Test
    void explicitAgentIdIsPreservedWhenProvidedByCaller() throws Exception {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of());
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        provider.prefetch("饮品偏好", Map.of("user_id", "request-user", "agent_id", "request-agent")).join();

        assertThat(store.searchRequests).singleElement().satisfies(request -> {
            assertThat(request.scope().userId()).isEqualTo("request-user");
            assertThat(request.scope().agentId()).isEqualTo("request-agent");
        });
    }

    @Test
    void trustedPersonalScopeDoesNotInheritClientSessionForCrossSessionRecall() {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of());
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, new MiddlewareProperties.Memory());
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext
                .attachPersonal(metadata, com.openjiuwen.service.adapters.agentcore.harness.memory
                        .TenantMemoryOptions.personal("local", "default", "jiuwenswarm-user", "main_agent", ""));
        metadata.put("session_id", "client-forged-session");

        provider.prefetch("remember", metadata).join();

        assertThat(store.searchRequests).singleElement()
                .satisfies(request -> assertThat(request.scope().sessionId()).isEmpty());
    }

    @Test
    void prefetchDropsRecordsBelowRelativeScoreFloor() throws Exception {
        // 缺口（issue #123）：召回无相关性下限时，低分无关记忆与相关记忆一起全量注入
        // prompt，还会经写回再次入库被放大。默认下限 = 0.2 × top1 分数。
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "相关记忆：用户喜欢拿铁", Map.of("score", 0.9), Map.of()),
                new MemoryRecord("m-2", "边缘记忆：用户喝过一次美式", Map.of("score", 0.5), Map.of()),
                new MemoryRecord("m-3", "无关记忆：今天是周五", Map.of("score", 0.15), Map.of())));
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, new MiddlewareProperties.Memory());

        String block = provider.prefetch("饮品偏好", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("相关记忆：用户喜欢拿铁")
                .contains("边缘记忆：用户喝过一次美式")
                .doesNotContain("无关记忆：今天是周五");
        // 下限在检索之后过滤，不改变检索请求本身
        assertThat(store.searchRequests).singleElement()
                .satisfies(request -> assertThat(request.topK()).isEqualTo(5));
    }

    @Test
    void prefetchKeepsAllRecordsWhenFloorDisabled() throws Exception {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "相关记忆：用户喜欢拿铁", Map.of("score", 0.9), Map.of()),
                new MemoryRecord("m-3", "无关记忆：今天是周五", Map.of("score", 0.15), Map.of())));
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        memory.setPrefetchMinScoreRatio(0);
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        String block = provider.prefetch("饮品偏好", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("相关记忆：用户喜欢拿铁")
                .contains("无关记忆：今天是周五");
    }

    @Test
    void prefetchDropsAllRecordsWhenTopScoreBelowAbsoluteFloor() throws Exception {
        // 相对下限按 top1 比例设阈，结构上永远保住 top1；"提问与所有记忆都无关"这种
        // 场景只能靠绝对下限把整块注入掐掉（issue #123）。
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "无关记忆：今天是周五", Map.of("score", 0.02), Map.of()),
                new MemoryRecord("m-2", "无关记忆：苏州园林门票", Map.of("score", 0.01), Map.of())));
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        memory.setPrefetchMinScoreRatio(0);
        memory.setPrefetchMinScore(0.05);
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        String block = provider.prefetch("量子纠缠的退相干时间", Map.of("user_id", "u")).join();

        assertThat(block).isEmpty();
    }

    @Test
    void prefetchAbsoluteFloorKeepsUnscoredRecords() throws Exception {
        // 无分数无法判定相关性，保持 fail-open；有分且低于绝对下限的才丢
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "无关记忆：今天是周五", Map.of("score", 0.02), Map.of()),
                new MemoryRecord("m-2", "无分数记忆", Map.of(), Map.of())));
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        memory.setPrefetchMinScoreRatio(0);
        memory.setPrefetchMinScore(0.05);
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        String block = provider.prefetch("量子纠缠的退相干时间", Map.of("user_id", "u")).join();

        assertThat(block).contains("无分数记忆").doesNotContain("无关记忆：今天是周五");
    }

    @Test
    void prefetchCombinesAbsoluteAndRelativeFloors() throws Exception {
        // 两个下限同时生效时取更严的一侧：0.2×0.9=0.18 与绝对值 0.3 都比 0.15 严
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "相关记忆：用户喜欢拿铁", Map.of("score", 0.9), Map.of()),
                new MemoryRecord("m-2", "边缘记忆：用户喝过一次美式", Map.of("score", 0.15), Map.of()),
                new MemoryRecord("m-3", "弱相关记忆：用户喝过茶", Map.of("score", 0.32), Map.of())));
        MiddlewareProperties.Memory memory = new MiddlewareProperties.Memory();
        memory.setPrefetchMinScore(0.3);
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, memory);

        String block = provider.prefetch("饮品偏好", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("相关记忆：用户喜欢拿铁")
                .contains("弱相关记忆：用户喝过茶")
                .doesNotContain("边缘记忆：用户喝过一次美式");
    }

    @Test
    void prefetchWithoutScoresKeepsAllRecords() throws Exception {
        // provider 不回传分数时无法判定相关性，保持原行为全量注入（fail-open）
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "无分数记忆一", Map.of(), Map.of()),
                new MemoryRecord("m-2", "无分数记忆二", Map.of(), Map.of())));
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, new MiddlewareProperties.Memory());

        String block = provider.prefetch("任意问题", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("无分数记忆一")
                .contains("无分数记忆二");
    }

    @Test
    void prefetchKeepsUnscoredRecordsAlongsideScoredOnes() throws Exception {
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "相关记忆：用户喜欢拿铁", Map.of("score", 0.9), Map.of()),
                new MemoryRecord("m-3", "无关记忆：今天是周五", Map.of("score", 0.15), Map.of()),
                new MemoryRecord("m-4", "无分数记忆", Map.of(), Map.of())));
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, new MiddlewareProperties.Memory());

        String block = provider.prefetch("饮品偏好", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("相关记忆：用户喜欢拿铁")
                .contains("无分数记忆")
                .doesNotContain("无关记忆：今天是周五");
    }

    @Test
    void prefetchDropsRecordsBelowFloorWhenScoreIsInRaw() throws Exception {
        // 评审修复（P2）：mem0 把 score 放在原始记录顶层（raw），provider metadata
        // 里没有——scoreOf 需在 metadata 未命中时回落 raw，否则默认 provider 上限空转
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "相关记忆：用户喜欢拿铁", Map.of(), Map.of("score", 0.9)),
                new MemoryRecord("m-3", "无关记忆：今天是周五", Map.of(), Map.of("score", 0.15))));
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, new MiddlewareProperties.Memory());

        String block = provider.prefetch("饮品偏好", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("相关记忆：用户喜欢拿铁")
                .doesNotContain("无关记忆：今天是周五");
    }

    @Test
    void prefetchAppliesFloorAcrossMetadataAndRawScoreShapes() throws Exception {
        // 混合形状：top1 取分要跨 metadata/raw 两种摆放，漏读任一形状都算错下限
        RecordingMemoryStore store = new RecordingMemoryStore(List.of(
                new MemoryRecord("m-1", "相关记忆：用户喜欢拿铁", Map.of("score", 0.9), Map.of()),
                new MemoryRecord("m-3", "无关记忆：今天是周五", Map.of(), Map.of("score", 0.15))));
        MemoryStoreMemoryProvider provider = new MemoryStoreMemoryProvider(store, new MiddlewareProperties.Memory());

        String block = provider.prefetch("饮品偏好", Map.of("user_id", "u")).join();

        assertThat(block)
                .contains("相关记忆：用户喜欢拿铁")
                .doesNotContain("无关记忆：今天是周五");
    }

    @Test
    void thirdPartyPrefetchReportsUnfilteredRecordsOnly() {
        RecordingMemoryStore original = new RecordingMemoryStore(List.of(
                new MemoryRecord("high", "chosen", Map.of("score", 0.9), Map.of()),
                new MemoryRecord("low", "ignored", Map.of("score", 0.01), Map.of())));
        assertThat(ObservedMemoryStore.wrap(original, null)).isSameAs(original);
        List<String> ids = new ArrayList<>();
        MemoryStore observed = ObservedMemoryStore.wrap(original, (provider, query, topK) -> {
            assertThat(provider).isEqualTo("fake");
            assertThat(query).isEqualTo("query");
            return new MemorySearchObserver.Call() {
                @Override
                public void succeeded(List<MemoryRecord> records) {
                    records.forEach(record -> ids.add(record.memoryId()));
                }

                @Override
                public void rawResponse(int acceptedAttempt, String json) {
                    throw new AssertionError("no transport envelope for this third-party provider");
                }
            };
        });
        String prompt = new MemoryStoreMemoryProvider(observed, new MiddlewareProperties.Memory())
                .prefetch("query", Map.of()).join();
        assertThat(ids).containsExactly("high", "low");
        assertThat(prompt).contains("chosen").doesNotContain("ignored");
    }

    private static final class RecordingMemoryStore implements MemoryStore {
        private final List<MemoryRecord> records;
        private final List<MemorySearchRequest> searchRequests = new ArrayList<>();
        private final List<MemoryAddRequest> addRequests = new ArrayList<>();

        private RecordingMemoryStore(List<MemoryRecord> records) {
            this.records = records;
        }

        @Override
        public String getProvider() {
            return "fake";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public MemoryWriteResult add(MemoryAddRequest request) {
            addRequests.add(request);
            return new MemoryWriteResult(List.of(), Map.of());
        }

        @Override
        public List<MemoryRecord> search(MemorySearchRequest request) {
            searchRequests.add(request);
            return records;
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
