/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubClient;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Verifies the prebuilt skill synchroniser offline: the URL install with checksum and ledger, the skip of an
 * unchanged skill, the conflict checks, the stale cleanup and the provider limitation.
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
    void aProviderRowAndAnUnsafeNameAreRefused() throws Exception {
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
