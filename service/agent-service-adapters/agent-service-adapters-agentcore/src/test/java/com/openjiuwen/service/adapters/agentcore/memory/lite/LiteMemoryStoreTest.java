/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory.lite;

import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryMessage;
import com.openjiuwen.service.adapters.common.memory.MemoryScope;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class LiteMemoryStoreTest {

    @TempDir
    Path root;

    @Test
    void writesAndSearchesInTheConfiguredWorkspaceWithoutAnApiKey() throws Exception {
        LiteMemoryStore store = new LiteMemoryStore(root);

        store.add(new MemoryAddRequest(
                new MemoryScope("developer", "", "", ""),
                List.of(new MemoryMessage("user", "prefers jasmine tea")),
                Map.of()));

        assertThat(store.getProvider()).isEqualTo("lite");
        assertThat(store.isAvailable()).isTrue();
        assertThat(Files.readString(root.resolve("memory").resolve("durable.md")))
                .contains("prefers jasmine tea");
        assertThat(store.search(new MemorySearchRequest(
                MemoryScope.empty(), "jasmine", 5, null, Map.of())))
                .isNotEmpty();
        store.close();
    }

    @Test
    void tenantLiteStoresAreIsolatedByStableIdentity() {
        TenantLiteMemoryStoreProvider provider = new TenantLiteMemoryStoreProvider(root);
        var first = provider.create(TenantMemoryOptions.from(
                "group-a", "bot-a", "user-a", "agent-a", "session-a"));
        var second = provider.create(TenantMemoryOptions.from(
                "group-b", "bot-b", "user-b", "agent-b", "session-b"));
        var sameTenant = provider.create(TenantMemoryOptions.from(
                "group-a", "bot-a", "user-a", "agent-a", "session-b"));

        assertThat(sameTenant).isSameAs(first);
        assertThat(second).isNotSameAs(first);
        assertThat(provider.size()).isEqualTo(2);
        first.add(new MemoryAddRequest(
                MemoryScope.empty(),
                List.of(new MemoryMessage("user", "tenant-a only")),
                Map.of()));
        assertThat(second.search(new MemorySearchRequest(
                MemoryScope.empty(), "tenant-a", 5, null, Map.of()))).isEmpty();
        provider.close();
    }

    @Test
    void concurrentWritesDoNotLoseDurableEntries() throws Exception {
        LiteMemoryStore store = new LiteMemoryStore(root);
        int writerCount = 8;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(writerCount, writerCount, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(writerCount), runnable -> {
            Thread thread = new Thread(runnable, "lite-memory-writer");
            thread.setDaemon(true);
            return thread;
        });
        CountDownLatch ready = new CountDownLatch(writerCount);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int index = 0; index < writerCount; index++) {
                int writer = index;
                executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    store.add(new MemoryAddRequest(
                            MemoryScope.empty(),
                            List.of(new MemoryMessage("user", "parallel-write-" + writer)),
                            Map.of()));
                    return null;
                });
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            String durable = Files.readString(root.resolve("memory").resolve("durable.md"));
            for (int index = 0; index < writerCount; index++) {
                assertThat(durable).contains("parallel-write-" + index);
            }
        } finally {
            executor.shutdownNow();
            store.close();
        }
    }
}
