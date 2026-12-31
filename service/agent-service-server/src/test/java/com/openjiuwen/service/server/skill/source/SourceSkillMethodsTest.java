/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.PrebuiltSkillDownload;
import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.skill.SkillStore;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies the RPCs of the skill sources against a hub on the loopback interface.
 *
 * @since 2026-12-28
 */
class SourceSkillMethodsTest {
    private static final String SKILL = FakeSkillHub.SKILL;
    private static final String SECRET = "test-only-key";

    @TempDir
    Path home;

    private final Map<String, String> environment = new HashMap<>();
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private FakeSkillHub hub;
    private SkillStore store;

    @BeforeEach
    void start() throws IOException {
        hub = new FakeSkillHub();
        store = new SkillStore(home.resolve("workspace/skills"), home.resolve("builtin"), null);
        rows.add(row("hub-a", Map.of()));
    }

    @AfterEach
    void stop() {
        hub.close();
    }

    @Test
    void providers_personalEdition_offersThePublicHub() throws IOException {
        rows.clear();
        assertThat(ask("personal", "skills.source.providers", Map.of())).containsEntry("success", true)
                .containsEntry("providers", List.of(Map.of("source_id", "swarmskillhub", "provider_type",
                        "swarmskillhub", "display_name", "SwarmSkillHub", "enabled", true, "priority", 100L,
                        "capabilities", List.of("check_updates", "get_artifact", "search"))));
        assertThat(ask("skills.source.providers")).containsEntry("providers", List.of());
    }

    @Test
    void providers_configuredRows_keepDisabledSourcesAndSkipOtherRows() throws IOException {
        rows.add(row("hub-b", Map.of("enabled", false, "priority", 5, "capabilities", List.of("search"),
                "options", Map.of("display_name", "Hub B"))));
        rows.add(row("hub-a", Map.of("priority", 9)));
        Map<String, Object> connector = row("hub-c", Map.of());
        connector.put("kind", "connector");
        rows.add(connector);
        Map<String, Object> off = row("hub-d", Map.of());
        off.put("enabled", 0);
        rows.add(off);

        Map<String, Object> answer = ask("skills.source.providers");

        List<Map<String, Object>> providers = maps(answer.get("providers"));
        assertThat(providers).extracting(provider -> provider.get("source_id")).containsExactly("hub-b", "hub-a");
        assertThat(providers.get(0)).containsEntry("enabled", false).containsEntry("display_name", "Hub B")
                .containsEntry("capabilities", List.of("search"));
        assertThat(answer.toString()).doesNotContain("127.0.0.1");
    }

    @Test
    void search_unusableEntry_failsAloneWithItsReason() throws IOException {
        rows.add(row("hub-b", Map.of("provider_type", "other")));
        rows.add(row("hub-c", Map.of("verify_ssl", "no")));
        rows.add(row("hub-d", Map.of("capabilities", List.of("fly"))));

        assertThat(maps(ask("skills.source.providers").get("providers"))).hasSize(1);
        assertFailure(search("hub-b"), "source_misconfigured", "provider_type is not registered: other");
        assertFailure(search("hub-c"), "source_misconfigured", "verify_ssl must be a boolean");
        assertFailure(search("hub-d"), "source_misconfigured", "does not implement [fly]");
        assertThat(search("hub-a")).containsEntry("success", true);
    }

    @Test
    void search_defaults_answerCardsAndSendTheDefaultOrder() throws IOException {
        hub.entry.putAll(Map.of("display_name", "Contract", "short_desc", "Short", "publisher_name", "Ann",
                "install_count", 7, "update_time", 99, "labels", List.of(Map.of("name", "one"), "two"),
                "versions", List.of(Map.of("version_id", "v1"), "v2"), "token", "private", "download_url", "private"));

        Map<String, Object> answer = search("hub-a");

        assertThat(answer).containsEntry("success", true).containsEntry("source", "hub-a")
                .containsEntry("source_id", "hub-a").containsEntry("page", 1L).containsEntry("page_size", 20L)
                .containsEntry("count", 1).containsEntry("total", 1L).containsEntry("next_page", null);
        assertThat(answer.get("items")).isEqualTo(answer.get("skills"));
        Map<String, Object> card = maps(answer.get("items")).get(0);
        assertThat(card).containsEntry("skill_id", SKILL).containsEntry("version_id", "v2")
                .containsEntry("version", "2.0.0").containsEntry("display_name", "Contract")
                .containsEntry("short_description", "Short").containsEntry("tags", List.of("one", "two"))
                .containsEntry("all_versions", List.of("v1", "v2")).containsEntry("owner_display_name", "Ann")
                .containsEntry("download_count", 7).containsEntry("updated_at", 99).containsEntry("accessible", true)
                .containsEntry("icon_uri", "").doesNotContainKey("fingerprint");
        assertThat(card.toString()).doesNotContain("private");
        assertThat(hub.requests).containsExactly(
                "/hub/api/v1/plugins?page=1&page_size=20&order_by=install_count&desc=true");
    }

    @Test
    void search_pageAndFilters_reachTheHubAsText() throws IOException {
        hub.items = List.of();
        hub.total = 101;
        Map<String, Object> answer = ask("skills.source.search", Map.of("source_id", "hub-a", "q", "a b&c", "page",
                "1", "page_size", "100", "filter", Map.of("author", "Ann", "desc", "false", "unknown", "x")));

        assertThat(answer).containsEntry("next_page", 2).containsEntry("items", List.of());
        assertThat(hub.requests).singleElement().asString().contains("page_size=100", "desc=false",
                "search_keyword=a+b&c", "publisher_name=Ann").doesNotContain("unknown");
    }

    @Test
    void search_unknownTotalAndNoMetadata_leavesThemOpen() throws IOException {
        hub.total = null;
        hub.entry.put("accessible", null);
        hub.entry.put("downloadable", null);
        Map<String, Object> answer = search("hub-a");
        assertThat(answer).containsEntry("success", true).containsEntry("total", null);
        assertThat(maps(answer.get("items")).get(0)).doesNotContainKey("metadata").containsEntry("tags", List.of());
    }

    @ParameterizedTest
    @CsvSource({"0", "101", "abc", "''"})
    void search_invalidPageSize_isRefusedWithoutRequest(String size) throws IOException {
        Map<String, Object> answer = ask("skills.source.search", Map.of("source_id", "hub-a", "page_size", size));
        assertThat(answer).containsEntry("success", false).containsEntry("error_code", "invalid_params");
        assertThat(hub.requests).isEmpty();
    }

    @Test
    void search_wrongParametersAndSources_answerTheirCodes() throws IOException {
        rows.add(row("off", Map.of("enabled", false)));
        rows.add(row("mute", Map.of("capabilities", List.of("get_artifact"))));
        rows.add(row("lost", Map.of("endpoint_ref", "env://NOT_SET")));
        assertFailure(ask("skills.source.search", Map.of()), "missing_params", "source_id is required");
        assertFailure(ask("skills.source.search", Map.of("source_id", "hub-a", "filter", "x")), "invalid_params",
                "filter must be an object");
        assertFailure(ask("skills.source.search", Map.of("source_id", "hub-a", "filter", Map.of("Token", "x"))),
                "invalid_params", "protected");
        assertFailure(search("nowhere"), "source_not_found", "nowhere");
        assertFailure(search("off"), "source_disabled", "off");
        assertFailure(search("mute"), "source_capability_unsupported", "search");
        assertFailure(search("lost"), "source_unavailable", "无法连接 SwarmSkillHub");
        assertThat(hub.requests).isEmpty();
    }

    @Test
    void search_hubFails_isUnavailableOrInvalid() throws IOException {
        hub.catalogueStatus = 503;
        assertFailure(search("hub-a"), "source_unavailable", "SwarmSkillHub API 错误 HTTP 503");
        hub.catalogueStatus = 200;
        hub.entry.put("asset_id", null);
        assertFailure(search("hub-a"), "source_response_invalid", "缺少 asset_id/latest_version/name");
        Map<String, Object> twin = Map.of("asset_id", "x", "latest_version", "1");
        hub.items = List.of(twin, twin);
        assertFailure(search("hub-a"), "source_response_invalid", "duplicate");
    }

    @Test
    void search_endpointByReference_readsTheEnvironment() throws IOException {
        environment.put("MY_HUB", hub.address() + "/");
        rows.set(0, row("hub-a", Map.of("endpoint_ref", "env://MY_HUB")));
        assertThat(search("hub-a")).containsEntry("success", true);
    }

    @Test
    void install_newSkill_writesTheRecordOfPython() throws IOException {
        Map<String, Object> answer = install("v1", Map.of());

        assertThat(answer).containsEntry("success", true);
        assertThat(map(answer.get("skill"))).containsOnlyKeys("installation_id", "name", "declared_name",
                "source_type", "source_id", "skill_id", "version_id", "version", "enabled", "installed", "removable",
                "consistency").containsEntry("installed", true).containsEntry("removable", true)
                .containsEntry("consistency", "ok").containsEntry("version", "v1").containsEntry("version_id", "v1");
        assertThat(record()).containsOnlyKeys("installation_id", "name", "declared_name", "entity_dir", "source_type",
                "source", "origin", "version", "installed_at", "updated_at", "enabled", "source_id", "skill_id",
                "version_id").containsEntry("origin", "hub-a:" + SKILL).containsEntry("source", "hub-a")
                .containsEntry("entity_dir", SKILL).containsEntry("source_type", "user");
        assertThat(store.localRecords()).isEmpty();
        assertThat(content()).isEqualTo(FakeSkillHub.body("v1"));
    }

    @Test
    void install_installedSkill_needsForceAndKeepsItsIdentity() throws IOException {
        install("v1", Map.of());
        Map<String, Object> before = record();

        assertFailure(install("v2", Map.of()), "skill_already_installed", SKILL + " is already installed from hub-a");
        assertThat(record()).isEqualTo(before);
        assertThat(content()).isEqualTo(FakeSkillHub.body("v1"));

        assertThat(install("v2", Map.of("force", true))).containsEntry("success", true);
        assertThat(record()).containsEntry("version_id", "v2")
                .containsEntry("installation_id", before.get("installation_id"))
                .containsEntry("installed_at", before.get("installed_at"));
        assertThat(content()).isEqualTo(FakeSkillHub.body("v2"));
    }

    @Test
    void install_presentation_prefersTheHubAndRefreshesTheTitle() throws IOException {
        Map<String, Object> card = Map.of("version", "INPUT", "author", "INPUT_AUTHOR", "display_name", "Title");
        install("v1", card);
        assertThat(record()).containsEntry("version", "INPUT").containsEntry("author", "INPUT_AUTHOR")
                .containsEntry("market_display_name", "Title").containsEntry("display_name", "Title");

        hub.artifacts.put("v2", Map.of("version", "2.0.0", "publisher_name", "Ann", "fingerprint", "f2"));
        Map<String, Object> answer = ask("skills.update", Map.of("source_id", "hub-a", "skill_id", SKILL,
                "target_version_id", "v2", "version", "INPUT", "author", "INPUT_AUTHOR", "display_name", "New"));
        assertThat(map(answer.get("skill"))).containsEntry("version", "2.0.0").containsEntry("author", "Ann")
                .containsEntry("display_name", "New").doesNotContainKeys("entity_dir", "origin", "fingerprint");
        assertThat(record()).containsEntry("fingerprint", "f2").containsEntry("display_name", "New");
    }

    @ParameterizedTest
    @CsvSource({
        "missing-url, artifact_descriptor_invalid, download_url",
        "gone, artifact_download_failed, HTTP 404",
        "bad-sha, artifact_checksum_mismatch, SHA256",
        "odd-sha, source_response_invalid, SHA-256",
        "denied-host, source_install_failed, 主机不在来源白名单: not-whitelisted.invalid",
        "user-info, source_install_failed, 用户信息",
        "file, source_install_failed, HTTP 或 HTTPS",
        "short, artifact_download_failed, content length",
        "no-zip, invalid_package, package",
        "no-skill, invalid_package, SKILL.md",
        "escape, invalid_package, leaves its directory",
        "signed-without-sha, artifact_signature_invalid, content_sha256",
        "bad-algorithm, artifact_signature_invalid, algorithm"})
    void update_badPackage_keepsTheInstalledVersion(String version, String code, String text) throws IOException {
        prepareBadPackages();
        install("v1", Map.of());
        Map<String, Object> before = record();

        Map<String, Object> answer = ask("skills.update", Map.of("source_id", "hub-a", "skill_id", SKILL,
                "version_id", version));

        assertFailure(answer, code, text);
        assertThat(answer.toString()).doesNotContain("private");
        assertThat(record()).isEqualTo(before);
        assertThat(content()).isEqualTo(FakeSkillHub.body("v1"));
        try (Stream<Path> entries = Files.list(home.resolve("workspace"))) {
            assertThat(entries).hasSize(1);
        }
    }

    private void prepareBadPackages() {
        Map<String, Object> noUrl = new HashMap<>();
        noUrl.put("download_url", null);
        hub.artifacts.put("missing-url", noUrl);
        hub.artifacts.put("gone", Map.of("download_url", hub.address() + "/packages/gone.zip?signature=private"));
        hub.artifacts.put("bad-sha", Map.of("checksum_sha256", "0".repeat(64)));
        hub.artifacts.put("odd-sha", Map.of("checksum_sha256", "abc"));
        hub.artifacts.put("denied-host", Map.of("download_url", "https://not-whitelisted.invalid/a.zip?k=private"));
        hub.artifacts.put("user-info", Map.of("download_url", "http://me:private@127.0.0.1/a.zip"));
        hub.artifacts.put("file", Map.of("download_url", "file:///etc/hosts"));
        hub.artifacts.put("short", Map.of("content_length", 1));
        hub.packages.put("no-zip", "plain text".getBytes(StandardCharsets.UTF_8));
        hub.packages.put("no-skill", FakeSkillHub.zip("README.md", "nothing"));
        hub.packages.put("escape", FakeSkillHub.zip("../SKILL.md", "---\nname: x\ndescription: y\n---\n"));
        Map<String, Object> unsure = new HashMap<>(signature("signed-without-sha", "HmacSHA256"));
        unsure.put("checksum_sha256", null);
        hub.artifacts.put("signed-without-sha", unsure);
        hub.artifacts.put("bad-algorithm", signature("bad-algorithm", "FixtureUnsupported"));
        environment.put(HubSignature.SECRET_VARIABLE, SECRET);
    }

    @Test
    void install_packageWithoutDescription_listsTheEntriesOfTheAuthor() throws IOException {
        hub.packages.put("v1", FakeSkillHub.zip("SKILL.md", "---\nname: " + SKILL + "\nfixture_extra: SENTINEL\n"
                + "tags: [alpha, beta]\nallowed_tools: [read_file]\n---\nBody\n"));

        assertThat(install("v1", Map.of())).containsEntry("success", true);

        assertThat(store.list()).singleElement().satisfies(skill -> assertThat(skill).containsEntry("name", SKILL)
                .containsEntry("description", "").containsEntry("fixture_extra", "SENTINEL")
                .containsEntry("tags", List.of("alpha", "beta")).containsEntry("allowed_tools", List.of("read_file")));
        assertThat(content()).isEqualTo("Body");
    }

    @Test
    void install_truncatedDownload_leavesNothing() throws IOException {
        hub.isTruncating = true;
        assertFailure(install("v1", Map.of()), "artifact_download_failed", "");
        assertThat(store.installations()).isEmpty();
        assertThat(store.names()).isEmpty();
    }

    @Test
    void install_plainHttpNotAllowed_isRefusedBeforeTheDownload() throws IOException {
        rows.set(0, row("hub-a", Map.of("allow_insecure_http", false)));
        assertFailure(install("v1", Map.of()), "artifact_descriptor_invalid", "HTTPS");
        assertThat(hub.requests).noneMatch(request -> request.contains("/packages/"));
    }

    @Test
    void install_signedPackage_isInstalledOnlyWithTheRightKey() throws IOException {
        hub.artifacts.put("v1", signature("v1", "HmacSHA256"));
        assertFailure(install("v1", Map.of()), "artifact_signature_invalid", "key is unavailable");

        environment.put(HubSignature.SECRET_VARIABLE, "another key");
        assertFailure(install("v1", Map.of()), "artifact_signature_invalid", "verification failed");

        environment.put(HubSignature.SECRET_VARIABLE, SECRET);
        assertThat(install("v1", Map.of())).containsEntry("success", true);
        assertThat(map(record().get("verification"))).containsEntry("verified", true)
                .containsEntry("content_sha256", FakeSkillHub.sha256(hub.packageOf("v1")))
                .containsEntry("scope", "skillhub-artifact-v1").containsKey("verified_at");
        assertThat(record().toString()).doesNotContain(SECRET);
    }

    @Test
    void install_nameOfAnotherSource_conflictsAlsoWithForce() throws IOException {
        rows.add(row("hub-b", Map.of()));
        install("v1", Map.of());
        for (boolean isForced : new boolean[] {false, true}) {
            assertFailure(install("v2", Map.of("source_id", "hub-b", "force", isForced)), "skill_name_conflict",
                    SKILL);
        }
        assertThat(store.installations()).hasSize(1);
        assertThat(content()).isEqualTo(FakeSkillHub.body("v1"));
    }

    @Test
    void install_skillOfTheUserOrTheAdministrator_isNotReplaced() throws IOException {
        Path skill = Files.createDirectories(home.resolve("workspace/skills/" + SKILL)).resolve("SKILL.md");
        Files.writeString(skill, "---\nname: " + SKILL + "\ndescription: Mine\n---\nMine\n");
        assertFailure(install("v1", Map.of("force", true)), "skill_name_conflict", "directory already exists");

        Files.writeString(home.resolve("workspace/skills/skills_state.json"), """
                {"installed_plugins": [{"name": "contract-skill", "entity_dir": "contract-skill",
                "source_type": "prebuilt", "source_id": "hub-a", "skill_id": "contract-skill",
                "version_id": "v1"}]}""");
        assertFailure(install("v2", Map.of("force", true)), "skill_name_conflict",
                "cannot overwrite prebuilt skill with user: " + SKILL);
        assertThat(Files.readString(skill)).contains("Mine");
    }

    @Test
    void install_wrongParameters_areRefusedWithoutRequest() throws IOException {
        for (String key : List.of("source_id", "skill_id", "version_id")) {
            Map<String, Object> params = new HashMap<>(Map.of("source_id", "hub-a", "skill_id", SKILL, "version_id",
                    "v1"));
            params.put(key, null);
            assertFailure(ask("skills.source.install", params), "missing_params", "are required");
            params.put(key, 1);
            assertFailure(ask("skills.source.install", params), "invalid_params", key + " must be a string");
        }
        assertFailure(install("v1", Map.of("force", "false")), "invalid_params", "force must be a boolean");
        assertThat(hub.requests).isEmpty();
    }

    @Test
    void update_sameVersion_answersTheRecordWithoutRequest() throws IOException {
        install("v1", Map.of());
        hub.requests.clear();
        Map<String, Object> answer = ask("skills.update", Map.of("source_id", "hub-a", "skill_id", SKILL,
                "target_version_id", "v1", "expected_current_version_id", "v0"));
        assertThat(answer).containsEntry("success", true);
        assertThat(map(answer.get("skill"))).containsAllEntriesOf(record()).containsEntry("installed", true)
                .containsEntry("removable", true).containsEntry("consistency", "ok");
        assertThat(hub.requests).isEmpty();
    }

    @Test
    void update_targetAndExpectedVersion_areHonoured() throws IOException {
        Map<String, Object> params = new HashMap<>(Map.of("source_id", "hub-a", "skill_id", SKILL,
                "target_version_id", "v2", "version_id", "v1", "expected_current_version_id", "v0"));
        assertFailure(ask("skills.update", params), "skill_not_found", "not found");
        install("v1", Map.of());
        assertFailure(ask("skills.update", params), "skill_version_conflict", "expected v0, current version is v1");
        params.put("expected_current_version_id", "v1");
        assertThat(ask("skills.update", params)).containsEntry("success", true);
        assertThat(record()).containsEntry("version_id", "v2");
        params.put("expected_current_version_id", true);
        assertFailure(ask("skills.update", params), "invalid_params", "expected_current_version_id");
        assertFailure(ask("skills.update", Map.of("source_id", "hub-a", "skill_id", SKILL)), "missing_params",
                "target_version_id");
    }

    @Test
    void update_skillUninstalledDuringTheDownload_staysUninstalled() throws IOException {
        install("v1", Map.of());
        hub.beforePackage = () -> store.uninstall(SKILL, "");
        assertFailure(ask("skills.update", Map.of("source_id", "hub-a", "skill_id", SKILL, "target_version_id", "v2")),
                "skill_not_found", "installed SkillRef was not found");
        assertThat(store.installations()).isEmpty();
        assertThat(store.names()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"true, true, available, true", "false, false, no_access, false", "'false', true, no_access, false",
        "true, false, not_downloadable, false"})
    void check_remoteStates_areTold(String accessible, boolean isDownloadable, String status, boolean hasUpdate)
            throws IOException {
        install("v1", Map.of());
        Map<String, Object> before = record();
        hub.entry.put("accessible", accessible);
        hub.entry.put("downloadable", isDownloadable);

        Map<String, Object> answer = ask("skills.updates.check");

        assertThat(record()).isEqualTo(before);
        assertThat(answer).containsEntry("success", true).containsEntry("count", 1);
        Map<String, Object> item = maps(answer.get("items")).get(0);
        assertThat(item).containsEntry("current_version_id", "v1").containsEntry("latest_version_id", "v2")
                .containsEntry("latest_version", "2.0.0").containsEntry("remote_status", status)
                .containsEntry("has_update", hasUpdate).containsEntry("accessible", "true".equals(accessible))
                .doesNotContainKeys("downloadable", "error_code", "fingerprint_matched");
        assertThat(item.get("checked_at")).asInstanceOf(InstanceOfAssertFactories.STRING).satisfies(
                checkedAt -> assertThat(OffsetDateTime.parse(checkedAt).getOffset()).isEqualTo(ZoneOffset.UTC));
    }

    @Test
    void check_sameFingerprintOrRemoved_isNoUpdate() throws IOException {
        hub.artifacts.put("v1", Map.of("fingerprint", "same"));
        hub.entry.put("fingerprint", "same");
        install("v1", Map.of());
        assertThat(maps(ask("skills.updates.check").get("items")).get(0)).containsEntry("has_update", false)
                .containsEntry("fingerprint_matched", true);
        hub.items = List.of();
        assertThat(maps(ask("skills.updates.check").get("items")).get(0)).containsEntry("remote_status", "removed")
                .containsEntry("accessible", false).containsEntry("has_update", false)
                .doesNotContainKey("latest_version_id");
    }

    @Test
    void check_failingSource_doesNotHideTheOthers() throws IOException {
        install("v1", Map.of());
        try (FakeSkillHub other = new FakeSkillHub()) {
            other.catalogueStatus = 503;
            other.packages.put("v1", FakeSkillHub.zip("SKILL.md",
                    "---\nname: other\ndescription: Other\n---\nOther\n"));
            rows.add(row("hub-b", Map.of("endpoint_ref", other.address())));
            assertThat(install("v1", Map.of("source_id", "hub-b"))).containsEntry("success", true);

            List<Map<String, Object>> items = maps(ask("skills.updates.check").get("items"));
            assertThat(items).extracting(item -> item.get("source_id")).containsExactly("hub-a", "hub-b");
            assertThat(items.get(0)).containsEntry("has_update", true);
            assertThat(items.get(1)).containsEntry("has_update", false).containsEntry("remote_status", "unknown")
                    .containsEntry("error_code", "update_check_failed").containsEntry("current_version_id", "v1");
        }
        rows.remove(1);
        assertThat(maps(ask("skills.updates.check", Map.of("source_ids", List.of("hub-b"))).get("items")))
                .singleElement().satisfies(item -> assertThat(item).containsEntry("error_code", "source_not_found"));
        assertThat(ask("skills.updates.check", Map.of("source_id", "none"))).containsEntry("count", 0);
        assertFailure(ask("skills.updates.check", Map.of("source_ids", "hub-a")), "invalid_params", "array");
    }

    @Test
    void prebuiltDownload_source_isCheckedLikeAnInstallation() throws IOException {
        hub.artifacts.put("v1", Map.of("version", "1.0.0"));
        hub.entry.put("publisher_name", "Ann");
        PrebuiltSkillDownload download = methods("enterprise").prebuiltDownload(rows);
        Path target = Files.createDirectory(home.resolve("target"));

        PrebuiltSkillDownload.Download result = download.fetch("hub-a", SKILL, "v1", target);

        assertThat(result.archive()).hasBinaryContent(hub.packageOf("v1")).hasParent(target);
        assertThat(result.version()).isEqualTo("1.0.0");
        assertThat(result.verification()).isNull();
        assertThat(download.authorOf("hub-a", SKILL)).isEqualTo("Ann");
        assertThat(download.authorOf("none", SKILL)).isEmpty();
        assertThatThrownBy(() -> download.fetch("none", SKILL, "v1", target))
                .hasMessage("skill source not found: none");
    }

    private Map<String, Object> signature(String version, String algorithm) {
        String signed = String.join("\n", "skillhub-artifact-v1", SKILL, version,
                FakeSkillHub.sha256(hub.packageOf(version)));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Map.of("signature", HexFormat.of().formatHex(mac.doFinal(signed.getBytes(StandardCharsets.UTF_8))),
                    "signature_algorithm", algorithm, "signature_encoding", "hex-lower",
                    "signature_scope", "skillhub-artifact-v1", "key_id", "default");
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    private Map<String, Object> row(String sourceId, Map<String, Object> changes) {
        Map<String, Object> entry = new HashMap<>(Map.of("source_id", sourceId, "provider_type", "swarmskillhub",
                "endpoint_ref", hub.address(), "allow_insecure_http", true,
                "download_policy", Map.of("allowed_hosts", List.of("127.0.0.1"))));
        entry.putAll(changes);
        return new HashMap<>(Map.of("template_id", "t-" + sourceId, "kind", "skill", "enabled", true,
                "source_entry", entry));
    }

    private Map<String, Object> search(String sourceId) throws IOException {
        return ask("skills.source.search", Map.of("source_id", sourceId));
    }

    private Map<String, Object> install(String version, Map<String, Object> changes) throws IOException {
        Map<String, Object> params = new HashMap<>(Map.of("source_id", "hub-a", "skill_id", SKILL, "version_id",
                version));
        params.putAll(changes);
        return ask("skills.source.install", params);
    }

    private Map<String, Object> ask(String method) throws IOException {
        return ask(method, Map.of());
    }

    private Map<String, Object> ask(String method, Map<String, Object> params) throws IOException {
        return ask("enterprise", method, params);
    }

    private Map<String, Object> ask(String edition, String method, Map<String, Object> params) throws IOException {
        return methods(edition).answer(new E2ARequestContext(method, params, "s1", "r1", "user", "web", false, null),
                store).getResult();
    }

    private SourceSkillMethods methods(String edition) {
        return new SourceSkillMethods(request -> rows, new ArtifactDownloads(), environment::get,
                EnterpriseEdition.resolve(edition, environment::get));
    }

    private Map<String, Object> record() {
        assertThat(store.installations()).hasSize(1);
        return store.installations().get(0);
    }

    private String content() {
        return String.valueOf(store.get(SKILL, "").get("content")).strip();
    }

    private static void assertFailure(Map<String, Object> answer, String code, String text) {
        assertThat(answer).containsEntry("success", false).containsEntry("error_code", code);
        assertThat(answer.get("error_message")).asInstanceOf(InstanceOfAssertFactories.STRING).contains(text);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
