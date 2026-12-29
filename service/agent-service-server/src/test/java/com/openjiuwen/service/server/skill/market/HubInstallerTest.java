/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.bridge.HandlerResult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the installation of a hub skill.
 *
 * @since 2026-12-28
 */
class HubInstallerTest {
    private static final String INSTALL = "skills.teamskillshub.install";

    @TempDir
    private Path home;
    private FakeHub hub;

    @BeforeEach
    void createHub() {
        hub = new FakeHub(home);
    }

    private HandlerResult install() {
        return install(Map.of());
    }

    private HandlerResult install(Map<String, ?> extra) {
        Map<String, Object> params = new LinkedHashMap<>(Map.of("asset_id", FakeHub.ASSET, "force", false));
        params.putAll(extra);
        return hub.call(INSTALL, params);
    }

    private static Map<?, ?> skillOf(HandlerResult result) {
        assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
        assertThat(result.getResult()).containsEntry("success", true);
        return (Map<?, ?>) result.getResult().get("skill");
    }

    private void assertNothingInstalled() {
        assertThat(hub.store.names()).isEmpty();
        assertThat(hub.store.localRecords()).isEmpty();
        assertThat(hub.store.installations()).isEmpty();
    }

    private static void assertFailed(HandlerResult result, String detail) {
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult()).containsEntry("success", false).containsEntry("detail", detail)
                .containsEntry("detail_key", "skills.teamskillshub.errors.installFailed")
                .containsEntry("code", "SKILLHUB_INSTALL_FAILED");
    }

    private static void assertRefused(HandlerResult result, String code, String message) {
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo(code);
        assertThat(result.getMessage()).isEqualTo(message);
        assertThat(result.getDetails()).containsEntry("message", message);
    }

    @Test
    void install_newSkill_isRecordedAndListed() {
        // Given a package that wraps the skill in two directories, as those of the hub do
        hub.offer("1.0.0", "team/team/SKILL.md", FakeHub.document("team"), "team/team/roles/one.md", "role",
                "team/README.md", "outside");

        // When
        Map<?, ?> skill = skillOf(install(Map.of("display_name", "Shown")));

        // Then
        assertThat(skill.get("name")).isEqualTo("team");
        assertThat(skill.get("display_name")).isEqualTo("Shown");
        assertThat(skill.get("source")).isEqualTo("teamskillshub");
        assertThat(skill.get("asset_id")).isEqualTo(FakeHub.ASSET);
        assertThat(Path.of(skill.get("path").toString()).resolve("roles/one.md")).hasContent("role");
        assertThat(hub.requests).containsExactly("/api/v1/artifacts/asset-1 {is_cli_download=true}", "download abc");
        assertThat(hub.store.list()).singleElement().satisfies(listed -> assertThat(listed)
                .containsEntry("name", "team").containsEntry("source", "teamskillshub")
                .containsEntry("origin", "teamskillshub:asset-1").containsEntry("display_name", "Shown")
                .containsEntry("version", "1.0.0").containsEntry("removable", true));
        assertThat(hub.store.localRecords()).singleElement().satisfies(entry -> assertThat(entry)
                .containsOnlyKeys("name", "display_name", "origin", "source", "installed_at"));
        assertThat(hub.store.installations()).singleElement().satisfies(entry -> assertThat(entry)
                .containsOnlyKeys("name", "display_name", "marketplace", "commit", "source", "installed_at", "enabled")
                .containsEntry("marketplace", "teamskillshub").containsEntry("commit", "")
                .containsEntry("enabled", true));
    }

    @Test
    void install_newSkill_keepsCopyOfVersion() throws Exception {
        String document = FakeHub.document("team");
        hub.offer("1.0.0", "SKILL.md", document, "b.md", "two", "__pycache__/x.py", "cache", "z.pyc", "cache");

        Path skill = Path.of(skillOf(install()).get("path").toString());

        // The checksum is that of compute_content_checksum of the Python kernel: name, NUL, content, NUL.
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("SKILL.md\0" + document + "\0b.md\0two\0").getBytes(StandardCharsets.UTF_8)));
        JsonNode index = new ObjectMapper().readTree(skill.resolve(".archive/versions/index.json").toFile());
        assertThat(index.path("schema_version").asInt()).isEqualTo(2);
        assertThat(index.path("current_version").asText()).isEqualTo("1.0.0");
        assertThat(index.path("installed_asset_id").asText()).isEqualTo(FakeHub.ASSET);
        JsonNode version = index.path("versions").path(0);
        assertThat(version.path("checksum_sha256").asText()).isEqualTo(expected);
        assertThat(version.path("source").asText()).isEqualTo("skillhub");
        assertThat(version.path("created_at").asText()).matches("\\d{4}-.*\\.\\d{6}\\+00:00");
        Path copy = skill.resolve(".archive/versions/content").resolve(version.path("storage_id").asText());
        assertThat(copy.resolve("b.md")).hasContent("two");
        assertThat(copy.resolve(".archive")).doesNotExist();
        JsonNode origin = new ObjectMapper().readTree(skill.resolve(".archive/hub-provenance.json").toFile());
        assertThat(origin.path("hub_url").asText()).isEqualTo("https://hub.example");
        assertThat(origin.path("artifact_sha256").asText()).isEqualTo("abc");
        assertThat(origin.path("content_sha256").asText()).isEqualTo(expected);
        // The reader of skills.get finds the copy.
        assertThat(hub.store.get("team", "1.0.0")).containsEntry("version", "1.0.0");
    }

    @Test
    void install_sameVersionAgain_answersWithoutDisplayName() {
        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"));
        install(Map.of("display_name", "Shown"));
        hub.requests.clear();

        assertThat(skillOf(install(Map.of("display_name", "Shown"))).keySet()).map(Object::toString)
                .containsExactlyInAnyOrder("name", "source", "asset_id", "path");
        assertThat(hub.requests).hasSize(1);

        // An explicit version needs no request at all.
        hub.requests.clear();
        skillOf(install(Map.of("version", "1.0.0")));
        assertThat(hub.requests).isEmpty();
        assertThat(hub.store.list()).hasSize(1);
    }

    @Test
    void install_otherVersion_isRefusedEvenWithForce() {
        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"));
        install();
        hub.offer("2.0.0", "SKILL.md", FakeHub.document("renamed"));

        assertRefused(install(Map.of("force", true)), "SKILL_NAME_CONFLICT",
                "本地已安装 Skill: team（本地版本 v1.0.0，市场版本 v2.0.0），请先卸载后重新安装以升级");
        assertThat(hub.store.names()).containsExactly("team");
    }

    @Test
    void install_nameTakenByLocalSkill_leavesItAlone() throws IOException {
        Path local = Files.createDirectories(hub.skills.resolve("team")).resolve("SKILL.md");
        Files.writeString(local, FakeHub.document("team") + "mine");
        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"));

        assertRefused(install(), "SKILL_NAME_CONFLICT", "本地已存在同名 Skill: team");
        assertThat(local).content().endsWith("mine");
        assertThat(hub.store.installations()).isEmpty();
    }

    @Test
    void install_nameOfBuiltinSkill_isRefused() throws IOException {
        Files.writeString(Files.createDirectories(home.resolve("builtin/team")).resolve("SKILL.md"),
                FakeHub.document("team"));
        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"));

        assertThatThrownBy(this::install).isInstanceOfSatisfying(SkillPackageException.class,
                error -> assertThat(error.code()).isEqualTo("SKILL_IS_BUILTIN"));
    }

    @Test
    void install_unknownAsset_failsWithoutEffect() {
        assertFailed(install(), "Team Skills Hub API 错误 HTTP 404");
        assertNothingInstalled();
    }

    @Test
    void install_refusedDownload_fails() {
        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"));
        hub.downloadFailure = new HubFailure(HubFailure.HOST_NOT_ALLOWED, "host 不在白名单: evil.example", 0, null);

        assertFailed(install(), "host 不在白名单: evil.example");
        assertNothingInstalled();
    }

    @Test
    void install_unusablePackage_reportsTheFormOfPython() {
        hub.offer("1.0.0");
        hub.archive = "no zip".getBytes(StandardCharsets.UTF_8);
        assertFailed(install(), "下载内容不是有效 ZIP 文件");

        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"), "../evil", "x");
        assertFailed(install(), "ZIP 包含非法路径");

        hub.offer("1.0.0", "README.md", "text");
        assertRefused(install(), "SKILL_INVALID_PACKAGE", "下载内容不完整，未找到 SKILL.md");

        hub.offer("1.0.0", "SKILL.md", "no front matter");
        assertThatThrownBy(this::install).isInstanceOfSatisfying(SkillPackageException.class,
                error -> assertThat(error.code()).isEqualTo("SKILL_INVALID_METADATA"));

        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"), ".archive/versions/index.json", "{}");
        assertThatThrownBy(this::install).isInstanceOfSatisfying(SkillPackageException.class,
                error -> assertThat(error.code()).isEqualTo("SKILL_RESERVED_PATH"));
        assertNothingInstalled();
        assertThat(home.resolve("evil")).doesNotExist();
    }

    @Test
    void install_skillPack_isRefusedInEveryForm() {
        String document = FakeHub.document("pack");
        List<String[]> packs = List.of(
                new String[] {"pack/SKILL.md", document, "pack/skillpack.lock.json", "{}"},
                new String[] {"SKILL.md", document.replace("name:", "kind: skillpack\nname:")},
                new String[] {"plugin.yaml", "metadata:\n  tags: [openjiuwen-skillpack-v1]\n", "pack/SKILL.md",
                    document});
        for (String[] pack : packs) {
            hub.offer("1.0.0", pack);
            assertRefused(install(), "SKILL_OPERATION_UNSUPPORTED", "SkillPack 安装尚未启用");
        }
        hub.offer("1.0.0", "SKILL.md", document);
        hub.answers.get("/api/v1/artifacts/asset-1").put("plugin_type", "skillpack");
        assertRefused(install(), "SKILL_OPERATION_UNSUPPORTED", "SkillPack 安装尚未启用");
        assertNothingInstalled();
    }

    @Test
    void install_planOfSkillPack_failsWhileTheFunctionIsOff() {
        assertThat(install(Map.of("plan_id", "p1", "confirmed", true)).getResult()).containsEntry("success", false)
                .containsEntry("detail", "SkillPack 安装需要用户确认且功能已启用").doesNotContainKey("code");

        hub.offer("1.0.0", "SKILL.md", FakeHub.document("team"));
        assertThat(install(Map.of("expected_skill_type", "skillpack")).getResult())
                .containsEntry("code", "SKILLPACK_VALIDATION_FAILED");
        assertNothingInstalled();
    }

    @Test
    void install_incompleteRequestOrArtifact_isRefused() {
        assertThat(hub.call(INSTALL, Map.of("asset_id", " ")).getResult())
                .containsEntry("detail", "缺少参数: asset_id");
        assertRefused(install(Map.of("output", home.resolve("elsewhere").toString())), "SKILL_OPERATION_UNSUPPORTED",
                "不支持自定义安装目录: output");

        hub.offer("", "SKILL.md", FakeHub.document("team"));
        assertRefused(install(), "SKILLHUB_INSTALL_FAILED", "marketplace 未返回可用版本号");
        hub.answers.get("/api/v1/artifacts/asset-1").remove("download_url");
        assertRefused(install(), "SKILLHUB_INSTALL_FAILED", "marketplace 未返回 download_url");
    }

    @Test
    void install_assetIdWithPath_cannotReachAnotherResource() {
        hub.call(INSTALL, Map.of("asset_id", "../plugins?x=1"));

        assertThat(hub.requests).containsExactly("/api/v1/artifacts/..%2Fplugins%3Fx%3D1 {is_cli_download=true}");
    }
}
