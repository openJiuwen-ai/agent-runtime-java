/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.server.skill.SkillStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Covers the search of SkillNet and its installations from GitHub in the background.
 *
 * @since 2026-12-28
 */
class SkillNetMarketTest {
    private static final String ADDRESS = "https://github.com/o/r/tree/main/.claude/demo";
    private static final String API = "https://api.github.com/repos/o/r/contents/.claude/demo";
    private static final String RAW = "https://raw.githubusercontent.com/o/r/main/.claude/demo/";

    @TempDir
    Path home;

    private final OnlineFixture markets = new OnlineFixture();
    private final Map<String, String> environment = new HashMap<>(Map.of("SKILLNET_MAX_RETRIES", "1"));
    private final SkillNetMarket market = new SkillNetMarket(markets, environment::get);

    @AfterEach
    void tearDown() {
        market.close();
    }

    private static Map<String, Object> entry(String type, String path) {
        return Map.of("type", type, "path", path, "download_url", "https://elsewhere.example/x");
    }

    private void publishDemo() {
        markets.on(API + "?ref=main", () -> List.of(entry("file", ".claude/demo/SKILL.md"),
                entry("dir", ".claude/demo/docs"), entry("symlink", ".claude/demo/link")));
        markets.on(API + "/docs?ref=main", () -> List.of(entry("file", ".claude/demo/docs/a b.md")));
        markets.on(RAW + "SKILL.md", () -> OnlineFixture.manifest("demo"));
        markets.on(RAW + "docs/a%20b.md", () -> "text".getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, Object> install(Map<String, Object> params) {
        SkillStore store = OnlineFixture.store(home);
        Map<String, Object> accepted = market.install(params, store, home, false);
        assertThat(accepted).containsEntry("success", true).containsEntry("pending", true);
        Map<String, Object> question = Map.of("install_id", accepted.get("install_id"));
        await().until(() -> !"pending".equals(market.status(question, home).get("status")));
        return market.status(question, home);
    }

    @Test
    void install_directory_isCompleteAndRecorded() {
        publishDemo();
        environment.put("GITHUB_TOKEN", "ghp_x");

        assertThat(install(Map.of("url", ADDRESS))).isEqualTo(Map.of("success", true, "status", "done", "skill",
                Map.of("name", "demo", "source", "skillnet")));

        assertThat(OnlineFixture.skills(home).resolve("demo/docs/a b.md")).hasContent("text");
        assertThat(OnlineFixture.store(home).localRecords()).singleElement().satisfies(entry -> assertThat(entry)
                .containsOnlyKeys("name", "origin", "source", "installed_at").containsEntry("origin", ADDRESS));
        assertThat(OnlineFixture.store(home).installations()).singleElement().satisfies(entry -> assertThat(entry)
                .containsOnlyKeys("name", "marketplace", "commit", "source", "installed_at", "enabled"));
        assertThat(markets.calls).hasSize(4).allSatisfy(call -> {
            assertThat(call.headers()).containsEntry("Authorization", "token ghp_x");
            assertThat(call.policy().allowedHosts()).isSubsetOf("api.github.com", "raw.githubusercontent.com");
            assertThat(call.policy().isInsecureHttpAllowed()).isFalse();
        });

        assertThat(install(Map.of("url", ADDRESS))).containsEntry("status", "failed")
                .containsEntry("detail_key", "skills.skillNet.errors.skillAlreadyInstalled");
        assertThat(install(Map.of("url", ADDRESS, "force", true))).containsEntry("status", "done");
    }

    @Test
    void install_mirrorOfTheOperator_neverSeesTheToken() {
        publishDemo();
        environment.putAll(Map.of("GITHUB_TOKEN", "ghp_x", "GITHUB_MIRROR", "https://mirror.example/"));
        markets.on("https://mirror.example/" + RAW + "SKILL.md", () -> OnlineFixture.manifest("demo"));
        markets.on("https://mirror.example/" + RAW + "docs/a%20b.md", () -> new byte[0]);

        assertThat(install(Map.of("url", ADDRESS))).containsEntry("status", "done");

        assertThat(markets.calls).filteredOn(call -> call.url().contains("mirror")).hasSize(2)
                .allSatisfy(call -> {
                    assertThat(call.headers()).isEmpty();
                    assertThat(call.policy().allowedHosts()).containsExactly("mirror.example");
                });
    }

    @Test
    void install_oneFileMissing_installsNothing() {
        publishDemo();
        markets.on(RAW + "docs/a%20b.md", () -> {
            throw new HubFailure(HubFailure.UNAVAILABLE, "no answer", 0, null);
        });

        assertThat(install(Map.of("url", ADDRESS))).containsEntry("success", false)
                .containsEntry("detail_key", "skills.skillNet.errors.downloadFailed");
        assertThat(OnlineFixture.store(home).names()).isEmpty();
    }

    @Test
    void install_failuresOfGitHub_haveTheirKeys() {
        Map<Integer, String> keys = Map.of(0, "githubNetwork", 401, "githubUnauthorized", 403, "githubRateLimited",
                404, "githubNotFound", 500, "githubApiError");
        keys.forEach((status, key) -> {
            markets.on(API + "?ref=main", () -> {
                throw new HubFailure(status == 0 ? HubFailure.UNAVAILABLE : HubFailure.REJECTED, "m", status, null);
            });
            assertThat(install(Map.of("url", ADDRESS))).containsEntry("success", false)
                    .containsEntry("status", "failed").containsEntry("detail_key", "skills.skillNet.errors." + key);
        });
    }

    @Test
    void install_listingTooLarge_isNoErrorOfGitHub() {
        markets.on(API + "?ref=main", () -> {
            throw new HubFailure(HubFailure.TOO_LARGE, "m", 200, null);
        });
        assertThat(install(Map.of("url", ADDRESS)))
                .containsEntry("detail_key", "skills.skillNet.errors.emptyDownloadResult");
    }

    @Test
    void install_addressWithoutDirectory_isAnEmptyDownload() {
        for (String url : List.of("https://github.com/openjiuwen/nonexistent-skill-e2e-404",
                "https://github.com.example/o/r/tree/main/x", "https://github.com/o/r/tree/main/../x")) {
            assertThat(install(Map.of("url", url))).isEqualTo(Map.of("success", false, "status", "failed", "detail", "",
                    "detail_key", "skills.skillNet.errors.emptyDownloadResult", "detail_params", Map.of("hint", "")));
        }
        assertThat(markets.calls).isEmpty();
    }

    @Test
    void install_answerThatLeavesTheDirectory_isRefused() {
        markets.on(API + "?ref=main", () -> List.of(entry("file", ".claude/demo/../../SKILL.md")));
        markets.on(RAW + "../../SKILL.md", () -> OnlineFixture.manifest("demo"));
        assertThat(install(Map.of("url", ADDRESS))).containsEntry("code", "SKILL_UNSAFE_PATH");

        markets.on(API + "?ref=main", () -> List.of(entry("file", "secret/SKILL.md")));
        assertThat(install(Map.of("url", ADDRESS)))
                .containsEntry("detail_key", "skills.skillNet.errors.downloadFailed");
        assertThat(OnlineFixture.store(home).names()).isEmpty();
    }

    @Test
    void install_endlessDirectories_stopAtTheLimit() {
        // The answer names the requested directory itself, so the listing would never end.
        markets.on(API + "?ref=main", () -> List.of(entry("dir", ".claude/demo")));

        assertThat(install(Map.of("url", ADDRESS)).get("detail").toString()).contains("超过下载限制");
        assertThat(markets.calls).hasSizeLessThan(300);
    }

    @Test
    void install_listingGitHubMayHaveCut_isRefused() {
        List<Object> entries = new ArrayList<>(Collections.nCopies(998, entry("symlink", ".claude/demo/link")));
        entries.add(entry("file", ".claude/demo/SKILL.md"));
        markets.on(API + "?ref=main", () -> entries);
        markets.on(RAW + "SKILL.md", () -> OnlineFixture.manifest("demo"));
        assertThat(install(Map.of("url", ADDRESS))).containsEntry("status", "done");

        entries.add(entry("symlink", ".claude/demo/link"));
        assertThat(install(Map.of("url", ADDRESS, "force", true))).containsEntry("status", "failed")
                .containsEntry("detail", "技能目录超过下载限制（单个目录少于 1000 项）");
    }

    @Test
    void install_directoryWithoutSkill_saysSo() {
        markets.on(API + "?ref=main", () -> List.of(entry("file", ".claude/demo/README.md")));
        markets.on(RAW + "README.md", () -> new byte[1]);
        assertThat(install(Map.of("url", ADDRESS)))
                .containsEntry("detail_key", "skills.skillNet.errors.skillMdNotFound");
    }

    @Test
    void install_addressOfTheFile_works() {
        markets.on(API + "/SKILL.md?ref=main", () -> entry("file", ".claude/demo/SKILL.md"));
        markets.on(RAW + "SKILL.md", () -> OnlineFixture.manifest("demo"));
        assertThat(install(Map.of("url", ADDRESS.replace("/tree/", "/blob/") + "/SKILL.md")))
                .containsEntry("status", "done");
    }

    @Test
    void install_damagedLedger_failsWithTheFallback() throws Exception {
        publishDemo();
        Files.createDirectories(OnlineFixture.skills(home));
        Files.writeString(OnlineFixture.skills(home).resolve("skills_state.json"), "damaged");

        assertThat(install(Map.of("url", ADDRESS)))
                .containsEntry("detail_key", "skills.skillNet.errors.installFailedFallback");
        assertThat(OnlineFixture.skills(home).resolve("demo")).doesNotExist();
    }

    @Test
    void install_wrongParameters_areRefusedAtOnce() {
        SkillStore store = OnlineFixture.store(home);
        assertThat(market.install(Map.of(), store, home, false)).containsEntry("detail", "缺少参数: url");
        for (String mirror : List.of("ftp://x", "https://mirror.example")) {
            assertThat(market.install(Map.of("url", ADDRESS, "mirror_url", mirror), store, home, false))
                    .containsEntry("detail_key", "skills.skillNet.errors.invalidMirrorUrl");
        }
    }

    @Test
    void status_pendingJob_isSeenByItsOwnerOnly() {
        CountDownLatch gate = new CountDownLatch(1);
        markets.on(API + "?ref=main", () -> {
            try {
                gate.await();
            } catch (InterruptedException error) {
                throw new IllegalStateException("The market was interrupted while it waited", error);
            }
            return List.of();
        });
        Map<String, Object> question = Map.of("install_id", market.install(Map.of("url", ADDRESS),
                OnlineFixture.store(home), home, false).get("install_id"));

        assertThat(market.status(question, home)).isEqualTo(Map.of("success", true, "status", "pending"));
        Map<String, Object> expired = Map.of("success", false, "detail", "安装会话已过期，请重新点击安装。", "detail_key",
                "skills.skillNet.errors.sessionExpired");
        assertThat(market.status(question, home.resolve("other"))).isEqualTo(expired);
        assertThat(market.status(Map.of("install_id", "0".repeat(32)), home)).isEqualTo(expired);
        assertThat(market.status(Map.of(), home)).containsEntry("detail", "缺少参数: install_id");
        gate.countDown();
    }

    @Test
    void search_keywordAndVector_sendTheirParameters() {
        String base = "http://api-skillnet.openkg.cn/v1/search?q=pdf%20%E8%A1%A8";
        Map<String, Object> found = new HashMap<>(Map.of("skill_name", "nano", "skill_url", "u", "stars", 3,
                "evaluation", Map.of()));
        markets.on(base + "&mode=keyword&limit=20&page=1&min_stars=0&sort_by=stars",
                () -> Map.of("success", true, "data", List.of(found)));
        markets.on(base + "&mode=vector&category=Dev&limit=5&threshold=0.5",
                () -> Map.of("success", false, "data", List.of(found)));

        Map<String, Object> result = market.search(Map.of("q", "pdf 表"));
        assertThat(result).containsEntry("count", 1).containsEntry("query", "pdf 表");
        assertThat(result.get("skills").toString()).isEqualTo(
                "[{skill_name=nano, skill_description=null, author=null, stars=3, skill_url=u, category=null}]");
        assertThat(market.search(Map.of("q", "pdf 表", "mode", "vector", "category", "Dev", "limit", "5",
                "threshold", "0.5"))).containsEntry("success", true).containsEntry("count", 0);
        assertThat(markets.calls).allSatisfy(call -> assertThat(call.headers()).isEmpty());
    }

    @Test
    void search_failures_areExplained() {
        assertThat(market.search(Map.of())).containsEntry("detail", "缺少参数: q");
        assertThat(market.search(Map.of("q", "x", "page", "one"))).containsEntry("detail", "参数 page 必须是整数");
        assertThat(market.search(Map.of("q", "x", "threshold", "high"))).containsEntry("detail",
                "参数 threshold 必须是数字");
        assertThat(market.search(Map.of("q", "x"))).containsEntry("detail_key",
                "skills.skillNet.errors.searchFailedFallback");
    }
}
