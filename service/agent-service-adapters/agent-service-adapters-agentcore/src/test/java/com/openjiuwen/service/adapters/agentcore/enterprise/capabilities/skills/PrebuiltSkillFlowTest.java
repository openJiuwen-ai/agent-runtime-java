/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubClient;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.PrebuiltSkillDownload;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillDirectoryLocks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Verifies the prebuilt skill synchroniser offline: the URL install with checksum and ledger, the skip of an
 * unchanged skill, the conflict checks, the stale cleanup and the rows that name a source.
 */
class PrebuiltSkillFlowTest {
    private static final String PACKAGE_URL = "https://bucket.obs.cn.myhuaweicloud.com/prebuilt-demo.zip";

    @TempDir
    Path workspace;

    @Test
    void aUrlRowInstallsTheSkillAndTheLedgerSkipsItOnTheNextSync() throws Exception {
        byte[] archive = zip(Map.of("prebuilt-demo/SKILL.md",
                "---\nname: demo-skill\nversion: 1.2.0\ndescription: Demo\n---\n# demo\n"));
        AtomicInteger fetches = new AtomicInteger();
        PrebuiltSkillInstaller installer = installer(archive, fetches);

        List<PrebuiltSkillInstaller.Result> first = installer.sync(List.of(row("skill-1", PACKAGE_URL,
                sha256(archive))));
        assertThat(first).singleElement().satisfies(result -> {
            assertThat(result.isOk()).isTrue();
            assertThat(result.skillId()).isEqualTo("skill-1");
            assertThat(result.skillName()).isEqualTo("demo-skill");
        });
        assertThat(fetches.get()).isEqualTo(1);
        assertThat(workspace.resolve("skills/demo-skill/SKILL.md")).exists();
        List<Map<String, Object>> records = new SkillState(workspace.resolve("skills")).records();
        assertThat(records).singleElement().satisfies(record -> {
            assertThat(record).containsEntry("name", "demo-skill")
                    .containsEntry("source_type", "prebuilt")
                    .containsEntry("origin", PACKAGE_URL)
                    .containsEntry("skill_id", "skill-1")
                    .containsEntry("version", "1.2.0")
                    .containsEntry("version_id", "1.2.0");
            assertThat(((Map<?, ?>) record.get("verification")).get("checksum_sha256"))
                    .isEqualTo(sha256(archive));
        });

        // The matching ledger record answers the row without another download.
        List<PrebuiltSkillInstaller.Result> second = installer.sync(List.of(row("skill-1", PACKAGE_URL,
                sha256(archive))));
        assertThat(second).singleElement().satisfies(result -> assertThat(result.isOk()).isTrue());
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void aChecksumMismatchAndAConflictLeaveTheWorkspaceUnchanged() throws Exception {
        byte[] archive = zip(Map.of("prebuilt-demo/SKILL.md", "---\nname: demo-skill\n---\n# demo\n"));
        PrebuiltSkillInstaller installer = installer(archive, new AtomicInteger());

        List<PrebuiltSkillInstaller.Result> mismatch = installer.sync(List.of(row("skill-1", PACKAGE_URL,
                "0".repeat(64))));
        assertThat(mismatch).singleElement().satisfies(result -> {
            assertThat(result.isOk()).isFalse();
            assertThat(result.error()).contains("sha256");
        });
        assertThat(workspace.resolve("skills/demo-skill")).doesNotExist();

        Files.createDirectories(workspace.resolve("skills/demo-skill"));
        Files.writeString(workspace.resolve("skills/demo-skill/SKILL.md"), "user skill");
        List<PrebuiltSkillInstaller.Result> conflict = installer.sync(List.of(row("skill-1", PACKAGE_URL,
                sha256(archive))));
        assertThat(conflict).singleElement().satisfies(result -> {
            assertThat(result.isOk()).isFalse();
            assertThat(result.error()).contains("conflict");
        });
        assertThat(workspace.resolve("skills/demo-skill/SKILL.md")).hasContent("user skill");
    }

    @Test
    void aDroppedRowRemovesTheStalePrebuiltSkillAndKeepsUserSkills() throws Exception {
        byte[] archive = zip(Map.of("prebuilt-demo/SKILL.md", "---\nname: demo-skill\n---\n# demo\n"));
        SkillState state = new SkillState(workspace.resolve("skills"));
        state.put(Map.of("name", "user-skill", "source_type", "user", "skill_id", "user-1"));
        PrebuiltSkillInstaller installer = installer(archive, new AtomicInteger());
        assertThat(installer.sync(List.of(row("skill-1", PACKAGE_URL, sha256(archive)))))
                .singleElement().satisfies(result -> assertThat(result.isOk()).isTrue());

        List<PrebuiltSkillInstaller.Result> empty = installer.sync(List.of());
        assertThat(empty).isEmpty();
        assertThat(workspace.resolve("skills/demo-skill")).doesNotExist();
        assertThat(workspace.resolve("skills/user-skill")).doesNotExist();
        assertThat(state.records()).singleElement()
                .satisfies(record -> assertThat(record).containsEntry("name", "user-skill"));
    }

    @Test
    void aProviderRowWithoutSourcesAndAnUnsafeNameAreRefused() throws Exception {
        byte[] archive = zip(Map.of("prebuilt-demo/SKILL.md", "---\nname: ../evil\n---\n# demo\n"));
        PrebuiltSkillInstaller installer = installer(archive, new AtomicInteger());

        Map<String, Object> provider = new java.util.LinkedHashMap<>(row("skill-2", PACKAGE_URL, ""));
        provider.put("source_id", "openjiuwen-hub");
        provider.put("version_id", "1.0.0");
        List<PrebuiltSkillInstaller.Result> results = installer.sync(List.of(provider));
        assertThat(results).singleElement().satisfies(result -> {
            assertThat(result.isOk()).isFalse();
            assertThat(result.error()).contains("provider_unsupported");
        });

        List<PrebuiltSkillInstaller.Result> unsafe = installer.sync(List.of(row("skill-3", PACKAGE_URL, "")));
        assertThat(unsafe).singleElement().satisfies(result -> {
            assertThat(result.isOk()).isFalse();
            assertThat(result.error()).contains("unsafe skill name");
        });
        assertThat(workspace.resolve("skills/../evil")).doesNotExist();
    }

    @Test
    void aSourceRowInstallsOnceAndFollowsItsVersion() throws Exception {
        List<String> fetched = new ArrayList<>();
        PrebuiltSkillInstaller installer = sourceInstaller(fetched);

        assertThat(installer.sync(List.of(sourceRow("v1")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());
        Map<String, Object> first = record();
        assertThat(first).containsEntry("name", "demo-skill").containsEntry("declared_name", "demo-skill")
                .containsEntry("entity_dir", "demo-skill").containsEntry("source_type", "prebuilt")
                .containsEntry("source", "hub-a").containsEntry("origin", "hub-a:asset-1")
                .containsEntry("source_id", "hub-a").containsEntry("skill_id", "asset-1")
                .containsEntry("version_id", "v1").containsEntry("version", "1.0.0").containsEntry("author", "Ann")
                .containsEntry("fingerprint", "f-v1").containsKeys("installation_id", "installed_at", "updated_at")
                .doesNotContainKey("verification");

        assertThat(installer.sync(List.of(sourceRow("v1")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());
        assertThat(fetched).containsExactly("hub-a:asset-1:v1");
        assertThat(record()).isEqualTo(first);

        installer.sync(List.of(sourceRow("v2")));
        assertThat(record()).containsEntry("version_id", "v2")
                .containsEntry("installation_id", first.get("installation_id"));
        assertThat(workspace.resolve("skills/demo-skill/SKILL.md")).content().contains("body v2");
        try (var entries = Files.list(workspace.resolve("skills"))) {
            assertThat(entries.map(path -> path.getFileName().toString()))
                    .noneMatch(name -> name.startsWith(".prebuilt-"));
        }

        installer.sync(List.of());
        assertThat(workspace.resolve("skills/demo-skill")).doesNotExist();
    }

    @Test
    void aFailedSourceRowKeepsThePreviousVersionAndNeverUsesTheUrl() throws Exception {
        List<String> fetched = new ArrayList<>();
        PrebuiltSkillInstaller installer = sourceInstaller(fetched);
        installer.sync(List.of(sourceRow("v1")));
        Map<String, Object> before = record();

        for (String version : List.of("missing", "broken")) {
            assertThat(installer.sync(List.of(sourceRow(version)))).singleElement()
                    .satisfies(result -> assertThat(result.isOk()).isFalse());
        }

        assertThat(record()).isEqualTo(before);
        assertThat(workspace.resolve("skills/demo-skill/SKILL.md")).content().contains("body v1");
    }

    @Test
    void aSkillOfTheUserWithTheSameIdIsNeitherReplacedNorRemoved() throws Exception {
        SkillState state = new SkillState(workspace.resolve("skills"));
        state.put(Map.of("name", "mine", "source_type", "user", "skill_id", "asset-1"));
        Files.createDirectories(workspace.resolve("skills/mine"));
        PrebuiltSkillInstaller installer = sourceInstaller(new ArrayList<>());

        assertThat(installer.sync(List.of(sourceRow("v1")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());

        assertThat(workspace.resolve("skills/mine")).isDirectory();
        assertThat(state.records()).extracting(record -> record.get("name")).containsExactly("mine", "demo-skill");
    }

    @Test
    void aRowThatChangesFromSourceToUrlIsInstalledAgain() throws Exception {
        PrebuiltSkillInstaller installer = sourceInstaller(new ArrayList<>());
        installer.sync(List.of(sourceRow("v1")));

        assertThat(installer.sync(List.of(row("asset-1", PACKAGE_URL, "")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());

        assertThat(workspace.resolve("skills/demo-skill/SKILL.md")).content().contains("from the url");
        assertThat(record()).containsEntry("origin", PACKAGE_URL).containsEntry("source", "enterprise-prebuilt")
                .doesNotContainKeys("source_id", "fingerprint");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../../victim", "..", ".", "a/../../../victim", "a\\b", "skills_state.json", ""})
    void aRecordedNameThatIsNoPlainNameNeverBecomesAPath(String name) throws Exception {
        Path tenant = workspace.resolve("tenant");
        Path victim = Files.createDirectories(workspace.resolve("victim"));
        Files.writeString(victim.resolve("SKILL.md"), "victim");
        Path own = Files.createDirectories(tenant.resolve("skills/own"));
        Files.writeString(own.resolve("SKILL.md"), "own");
        for (String key : List.of("name", "entity_dir")) {
            Map<String, Object> record = new LinkedHashMap<>(Map.of("source_type", "prebuilt", "skill_id", "asset-1",
                    "name", "left"));
            record.put(key, name);
            Files.writeString(tenant.resolve("skills/skills_state.json"), new ObjectMapper().writeValueAsString(
                    Map.of("installed_plugins", List.of(record))));

            // First as a skill no row names, then as the previous version of a row.
            sourceInstaller(tenant, new ArrayList<>()).sync(List.of());
            assertThat(victim.resolve("SKILL.md")).hasContent("victim");
            assertThat(own.resolve("SKILL.md")).hasContent("own");
            assertThat(tenant.resolve("skills/skills_state.json")).isRegularFile();
        }
        Files.writeString(tenant.resolve("skills/skills_state.json"), new ObjectMapper().writeValueAsString(
                Map.of("installed_plugins", List.of(Map.of("source_type", "prebuilt", "skill_id", "asset-1", "name",
                        name)))));
        assertThat(sourceInstaller(tenant, new ArrayList<>()).sync(List.of(sourceRow("v1")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());
        assertThat(victim.resolve("SKILL.md")).hasContent("victim");
        assertThat(own.resolve("SKILL.md")).hasContent("own");
    }

    @Test
    void aFailedRecordRemovesOnlyTheOwnSkill() throws Exception {
        // A directory in the place of the ledger lets every write fail.
        Files.createDirectories(workspace.resolve("skills/skills_state.json/blocked"));

        assertThat(sourceInstaller(new ArrayList<>()).sync(List.of(sourceRow("v1")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isFalse());

        assertThat(workspace.resolve("skills/demo-skill")).doesNotExist();
    }

    @Test
    void anInstallationWaitsForOtherChangesOfTheDirectoryAndRespectsThem() throws Exception {
        CountDownLatch isFetched = new CountDownLatch(1);
        PrebuiltSkillInstaller installer = new PrebuiltSkillInstaller(workspace, HubSettings.fromEnvironment(
                name -> null), new HubClient(HubSettings.fromEnvironment(name -> null), path -> "{}", url -> null),
                (sourceId, skillId, versionId, directory) -> {
                    isFetched.countDown();
                    return fetched(directory, versionId);
                });
        Path skill = Files.createDirectories(workspace.resolve("skills")).resolve("demo-skill");
        ReentrantLock lock = SkillDirectoryLocks.of(workspace.resolve("skills"));
        CompletableFuture<List<PrebuiltSkillInstaller.Result>> sync;
        lock.lock();
        try {
            sync = CompletableFuture.supplyAsync(() -> installer.sync(List.of(sourceRow("v1"))));
            assertThat(isFetched.await(10, TimeUnit.SECONDS)).isTrue();
            // What a user installs now, while the other thread cannot place its skill yet.
            Files.createDirectory(skill);
            Files.writeString(skill.resolve("SKILL.md"), "user skill");
        } finally {
            lock.unlock();
        }
        assertThat(sync.get(10, TimeUnit.SECONDS)).singleElement()
                .satisfies(result -> assertThat(result.error()).contains("skill_name_conflict"));
        assertThat(skill.resolve("SKILL.md")).hasContent("user skill");
    }

    @Test
    void twoRowsWhosePackagesShareANameConflictOnce() throws Exception {
        List<String> fetched = new ArrayList<>();
        PrebuiltSkillInstaller installer = sourceInstaller(fetched);
        Map<String, Object> second = sourceRow("v1");
        second.put("skill_id", "asset-2");

        for (int build = 0; build < 2; build++) {
            List<PrebuiltSkillInstaller.Result> results = installer.sync(List.of(sourceRow("v1"), second));
            assertThat(results.get(0).isOk()).isTrue();
            assertThat(results.get(1).error()).contains("skill_name_conflict: demo-skill");
        }
        assertThat(record()).containsEntry("skill_id", "asset-1");
        assertThat(fetched).containsExactly("hub-a:asset-1:v1", "hub-a:asset-2:v1");

        // Without the first row the name is free for the second one.
        Map<String, Object> changed = new LinkedHashMap<>(second);
        changed.put("version_id", "v2");
        assertThat(installer.sync(List.of(changed))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());
        assertThat(record()).containsEntry("skill_id", "asset-2");
    }

    @Test
    void aFailedRowPausesUntilItChanges() throws Exception {
        List<String> fetched = new ArrayList<>();
        for (int build = 0; build < 3; build++) {
            assertThat(sourceInstaller(fetched).sync(List.of(sourceRow("missing")))).singleElement()
                    .satisfies(result -> assertThat(result.error()).contains("skill source not found"));
        }
        assertThat(fetched).hasSize(1);
        assertThat(sourceInstaller(fetched).sync(List.of(sourceRow("v1")))).singleElement()
                .satisfies(result -> assertThat(result.isOk()).isTrue());
    }

    private PrebuiltSkillInstaller sourceInstaller(List<String> fetched) throws IOException {
        return sourceInstaller(workspace, fetched);
    }

    private PrebuiltSkillInstaller sourceInstaller(Path directoryOfTenant, List<String> fetched)
            throws IOException {
        byte[] byUrl = zip(Map.of("demo/SKILL.md", "---\nname: demo-skill\ndescription: Demo\n---\nfrom the url\n"));
        HubSettings settings = HubSettings.fromEnvironment(name -> null);
        HubClient client = new HubClient(settings, path -> "{}", url -> byUrl);
        return new PrebuiltSkillInstaller(directoryOfTenant, settings, client,
                (sourceId, skillId, versionId, directory) -> {
                    fetched.add(sourceId + ":" + skillId + ":" + versionId);
                    if ("missing".equals(versionId)) {
                        throw new IllegalStateException("skill source not found: " + sourceId);
                    }
                    return fetched(directory, versionId);
                });
    }

    private static PrebuiltSkillDownload.Download fetched(Path directory, String versionId) {
        try {
            Path archive = directory.resolve("package.zip");
            Files.write(archive, "broken".equals(versionId) ? new byte[] {1, 2} : zip(Map.of("demo/SKILL.md",
                    "---\nname: demo-skill\ndescription: Demo\n---\nbody " + versionId + "\n")));
            return new PrebuiltSkillDownload.Download(archive, "1.0.0", "Ann", "f-" + versionId, null);
        } catch (IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private Map<String, Object> sourceRow(String versionId) {
        Map<String, Object> row = row("asset-1", PACKAGE_URL, "");
        row.put("source_id", "hub-a");
        row.put("version_id", versionId);
        return row;
    }

    private Map<String, Object> record() {
        List<Map<String, Object>> records = new SkillState(workspace.resolve("skills")).records();
        assertThat(records).hasSize(1);
        return records.get(0);
    }

    private PrebuiltSkillInstaller installer(byte[] archive, AtomicInteger fetches) {
        HubSettings settings = HubSettings.fromEnvironment(name -> null);
        HubClient client = new HubClient(settings, path -> "{}", url -> {
            fetches.incrementAndGet();
            return archive;
        });
        return new PrebuiltSkillInstaller(workspace, settings, client);
    }

    private static Map<String, Object> row(String skillId, String packageUrl, String sha256) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        if (!sha256.isEmpty()) {
            data.put("sha256", sha256);
        }
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("skill_id", skillId);
        row.put("enabled", true);
        row.put("package_url", packageUrl);
        row.put("version_id", "1.2.0");
        row.put("data", data);
        return row;
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    private static String sha256(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
                .toLowerCase(Locale.ROOT);
    }
}
