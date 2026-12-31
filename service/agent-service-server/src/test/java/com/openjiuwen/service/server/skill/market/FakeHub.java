/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.skill.SkillStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A hub in memory, with one user who asks it.
 *
 * @since 2026-12-28
 */
final class FakeHub implements HubApi {
    static final String ASSET = "asset-1";

    /** Requests in the order they came: path and query, or {@code recommend} and body. */
    final List<String> requests = new ArrayList<>();
    final List<String> markets = new ArrayList<>();
    final Map<String, Map<String, Object>> answers = new LinkedHashMap<>();
    final List<Runnable> background = new ArrayList<>();
    final SkillStore store;
    final Path skills;
    byte[] archive = new byte[0];
    HubFailure downloadFailure;
    long now = 1_000_000_000_000L;

    private final HubSkillMethods methods = new HubSkillMethods(this,
            new HubCatalogCache(background::add, () -> now));

    FakeHub(Path home) {
        skills = home.resolve("agent/workspace/skills");
        store = new SkillStore(skills, home.resolve("builtin"), null);
    }

    HandlerResult call(String method, Map<String, Object> params) {
        return call(method, params, null);
    }

    HandlerResult call(String method, Map<String, Object> params, E2ARequestContext.TenantIdentity tenant) {
        return methods.answer(new E2ARequestContext(method, params, null, "r", "u", "web", false, null, tenant), store);
    }

    /**
     * Offers a skill package as the artifact of {@link #ASSET}.
     *
     * @param version version the hub names for the package
     * @param entries path and content of each file in turn
     */
    void offer(String version, String... entries) {
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("asset_id", ASSET);
        artifact.put("version", version);
        artifact.put("plugin_type", "swarmskill");
        artifact.put("download_url", "https://packages.example/one.zip?signature=secret");
        artifact.put("checksum_sha256", "abc");
        answers.put("/api/v1/artifacts/" + ASSET, artifact);
        archive = zip(entries);
    }

    static byte[] zip(String... entries) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream output = new ZipOutputStream(bytes)) {
            for (int index = 0; index < entries.length; index += 2) {
                output.putNextEntry(new ZipEntry(entries[index]));
                output.write(entries[index + 1].getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return bytes.toByteArray();
    }

    static String document(String name) {
        return "---\nname: " + name + "\ndescription: About " + name + "\n---\nBody of " + name + "\n";
    }

    void runBackground() {
        List<Runnable> tasks = List.copyOf(background);
        background.clear();
        tasks.forEach(Runnable::run);
    }

    @Override
    public HubApi at(String baseUrl) {
        markets.add(baseUrl);
        return this;
    }

    @Override
    public String baseUrl() {
        return "https://hub.example";
    }

    @Override
    public Map<String, Object> get(String path, Map<String, ?> query) {
        requests.add(path + " " + new TreeMap<>(query));
        return answer(path);
    }

    private Map<String, Object> answer(String path) {
        Map<String, Object> answer = answers.get(path);
        if (answer == null) {
            throw new HubFailure(HubFailure.NOT_FOUND, "Team Skills Hub API 错误 HTTP 404", 404, null);
        }
        return answer;
    }

    @Override
    public Map<String, String> credentials(String token, String systemToken) {
        return token.isEmpty() ? Map.of() : Map.of("Authorization", "Bearer " + token);
    }

    @Override
    public Map<String, Object> recommend(Map<String, Object> body, Map<String, String> headers) {
        requests.add("recommend " + body);
        return answer("recommend");
    }

    @Override
    public Path download(String url, String sha256, Path directory) {
        requests.add("download " + sha256);
        if (downloadFailure != null) {
            throw downloadFailure;
        }
        try {
            return Files.write(directory.resolve("package.zip"), archive);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
