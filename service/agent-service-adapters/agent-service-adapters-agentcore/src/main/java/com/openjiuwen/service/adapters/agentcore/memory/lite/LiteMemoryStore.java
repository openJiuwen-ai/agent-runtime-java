/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory.lite;

import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.memory.lite.MemoryIndexManager;
import com.openjiuwen.memory.lite.MemoryManagerParams;
import com.openjiuwen.memory.lite.MemorySettings;
import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryDeleteRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryGetRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryMessage;
import com.openjiuwen.service.adapters.common.memory.MemoryRecord;
import com.openjiuwen.service.adapters.common.memory.MemoryScope;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemoryWriteResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * In-process {@link MemoryStore} backed by Agent Core's lite memory index.
 *
 * <p>This is the local/personal track and the explicit lite validation track.
 * It keeps data under the host-provided workspace and never derives tenant
 * identity from business metadata. Callers select the track through host
 * configuration; the public memory protocol itself remains unchanged.</p>
 *
 * @since 0.1.0
 */
public final class LiteMemoryStore implements MemoryStore, AutoCloseable {
    /** Provider identifier used by configuration. */
    public static final String PROVIDER = "lite";

    private final Path workspaceRoot;
    private final Path memoryRoot;
    private final Workspace workspace;
    private final MemorySettings settings;
    private final ReentrantLock writeLock = new ReentrantLock();

    public LiteMemoryStore(Path workspaceRoot) {
        this(workspaceRoot, new MemorySettings());
    }

    public LiteMemoryStore(Path workspaceRoot, MemorySettings settings) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.memoryRoot = this.workspaceRoot.resolve("memory");
        this.workspace = new Workspace(this.workspaceRoot);
        this.settings = settings == null ? new MemorySettings() : settings;
        try {
            Files.createDirectories(this.memoryRoot);
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException("cannot create lite memory workspace", error);
        }
    }

    @Override
    public String getProvider() {
        return PROVIDER;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public MemoryWriteResult add(MemoryAddRequest request) {
        if (request == null || request.messages().isEmpty()) {
            throw new IllegalArgumentException("memory add messages must not be empty");
        }
        List<MemoryRecord> records = new ArrayList<>();
        StringBuilder content = new StringBuilder();
        for (MemoryMessage message : request.messages()) {
            if (message == null || message.content().isBlank()) {
                continue;
            }
            if (content.length() > 0) {
                content.append('\n');
            }
            content.append(message.content());
            records.add(new MemoryRecord("", message.content(),
                    Map.of("provider", PROVIDER), Map.of()));
        }
        if (content.length() > 0) {
            Path file = memoryRoot.resolve("durable.md");
            writeLock.lock();
            try {
                Files.createDirectories(file.getParent());
                String previous = Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
                String separator = previous.isEmpty() || previous.endsWith("\n") ? "" : "\n";
                Files.writeString(file, previous + separator + content, StandardCharsets.UTF_8);
            } catch (java.io.IOException error) {
                throw new IllegalStateException("lite memory write failed", error);
            } finally {
                writeLock.unlock();
            }
        }
        return new MemoryWriteResult(records, Map.of());
    }

    @Override
    public List<MemoryRecord> search(MemorySearchRequest request) {
        if (request == null || request.query().isBlank()) {
            return List.of();
        }
        int topK = request.topK() <= 0 ? 10 : Math.min(50, request.topK());
        MemoryIndexManager manager = MemoryIndexManager.get(new MemoryManagerParams(
                "lite", workspace, settings, null, null, "memory")).join();
        if (manager == null) {
            return List.of();
        }
        List<Map<String, Object>> rows = manager.search(request.query(), Map.of(
                "max_results", topK, "min_score", 0.1d)).join();
        return rows.stream().map(row -> new MemoryRecord("", String.valueOf(row.getOrDefault("snippet", "")),
                row, row)).toList();
    }

    @Override
    public Optional<MemoryRecord> get(MemoryGetRequest request) {
        if (request == null || request.memoryId().isBlank()) {
            return Optional.empty();
        }
        return search(new MemorySearchRequest(MemoryScope.empty(), request.memoryId(), 1, null, Map.of()))
                .stream().findFirst();
    }

    @Override
    public void delete(MemoryDeleteRequest request) {
        throw new UnsupportedOperationException("lite memory delete is not supported by the current index");
    }

    @Override
    public void close() {
        MemoryIndexManager.clearMemoryManagerCache();
    }
}
