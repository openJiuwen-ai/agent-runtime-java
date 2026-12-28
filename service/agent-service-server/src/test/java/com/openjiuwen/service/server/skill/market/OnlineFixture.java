/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.skill.SkillStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Markets that answer from memory, and the directories of one user.
 *
 * @since 2026-12-28
 */
final class OnlineFixture implements OnlineTransport {
    final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<String, Supplier<?>> answers = new ConcurrentHashMap<>();

    /** One request a market received. */
    record Call(String url, Map<String, String> headers, ArtifactDownloads.Policy policy) {
    }

    /**
     * Answers an address; the supplier may throw.
     *
     * @param url the complete address with its query
     * @param answer returns the document or the bytes of the file for each request
     */
    void on(String url, Supplier<?> answer) {
        answers.put(url, answer);
    }

    @Override
    public Object json(String url, Map<String, String> headers, ArtifactDownloads.Policy policy) {
        return answer(url, headers, policy);
    }

    @Override
    public Path file(String url, Map<String, String> headers, ArtifactDownloads.Policy policy, Path directory) {
        byte[] content = (byte[]) answer(url, headers, policy);
        try {
            return Files.write(Files.createTempFile(directory, "download", ""), content);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private Object answer(String url, Map<String, String> headers, ArtifactDownloads.Policy policy) {
        calls.add(new Call(url, headers, policy));
        Supplier<?> answer = answers.get(url);
        if (answer == null) {
            throw new HubFailure(HubFailure.NOT_FOUND, "unknown address", 404, null);
        }
        return answer.get();
    }

    static SkillStore store(Path home) {
        return new SkillStore(home.resolve("workspace/skills"), home.resolve("builtin"), null);
    }

    static Path skills(Path home) {
        return home.resolve("workspace/skills");
    }

    static E2ARequestContext request(String method, Map<String, Object> params) {
        return new E2ARequestContext(method, new HashMap<>(params), "s1", "r1", "u1", "web", false, null);
    }

    static byte[] manifest(String name) {
        return ("---\nname: " + name + "\ndescription: About " + name + "\n---\nbody\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    static byte[] zip(String entry, byte[] content) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream output = new ZipOutputStream(bytes)) {
            output.putNextEntry(new ZipEntry(entry));
            output.write(content);
            output.closeEntry();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return bytes.toByteArray();
    }
}
