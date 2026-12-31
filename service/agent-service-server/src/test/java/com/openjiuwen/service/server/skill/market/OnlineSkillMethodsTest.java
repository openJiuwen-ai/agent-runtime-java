/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * Covers the search over several markets, the token of ClawHub and its installations.
 *
 * @since 2026-12-28
 */
class OnlineSkillMethodsTest {
    private static final String TOKEN_MISSING = "skills.clawhub.errors.tokenNotConfigured";
    private static final String SEARCH = "https://clawhub.ai/api/v1/search?q=report&limit=20";

    @TempDir
    Path home;

    private final OnlineFixture markets = new OnlineFixture();
    private final Map<String, String> environment = new HashMap<>();
    private final List<E2ARequestContext> hubRequests = new ArrayList<>();
    private HubAnswer hubAnswer = request -> HandlerResult.ok(Map.of("success", true, "skills", List.of(Map.of(
            "asset_id", "a1", "name", "report", "display_name", "Report", "summary", "Writes reports",
            "plugin_type", "swarmskill")), "cache", Map.of("hit", true)));
    private SkillStore store;
    private OnlineSkillMethods methods;

    @BeforeEach
    void setUp() {
        store = OnlineFixture.store(home);
        methods = methods(Duration.ofSeconds(30));
    }

    @AfterEach
    void tearDown() {
        methods.close();
    }

    private OnlineSkillMethods methods(Duration timeout) {
        SkillMethods hub = new SkillMethods() {
            @Override
            public Set<String> methods() {
                return Set.of();
            }

            @Override
            public HandlerResult answer(E2ARequestContext request, SkillStore skills) {
                hubRequests.add(request);
                return hubAnswer.to(request);
            }
        };
        return new OnlineSkillMethods(hub, markets, environment::get, timeout);
    }

    private Map<String, Object> call(String method, Map<String, Object> params) throws IOException {
        HandlerResult result = methods.answer(OnlineFixture.request(method, params), store);
        assertThat(result.isSuccess()).isTrue();
        return result.getResult();
    }

    private JsonNode ledger() throws IOException {
        return new ObjectMapper().readTree(OnlineFixture.skills(home).resolve("skills_state.json").toFile());
    }

    @Test
    void token_setAndRead_isMaskedByCharacters() throws IOException {
        Map<String, String> masks = Map.of("", "", "abcd5678", "********", "abcd56789", "abcd*6789",
                "  abcd-1234-efgh-5678  ", "abcd" + "*".repeat(11) + "5678",
                "a".repeat(1000), "aaaa" + "*".repeat(992) + "aaaa",
                "令牌-CLI_TOKEN!@#2026", "令牌-C" + "*".repeat("令牌-CLI_TOKEN!@#2026".length() - 8) + "2026");
        for (Map.Entry<String, String> mask : masks.entrySet()) {
            assertThat(call("skills.clawhub.set_token", Map.of("token", mask.getKey())))
                    .isEqualTo(Map.of("success", true, "token", mask.getValue()));
            assertThat(call("skills.clawhub.get_token", Map.of()))
                    .isEqualTo(Map.of("success", true, "token", mask.getValue(), "has_token",
                            !mask.getKey().isEmpty()));
        }
        assertThat(ClawHubToken.mask("😀😀😀😀😀😀😀😀😀")).isEqualTo("😀😀😀😀*😀😀😀😀");
    }

    @Test
    void setToken_existingLedger_keepsEverythingElse() throws IOException {
        Files.createDirectories(OnlineFixture.skills(home));
        Files.writeString(OnlineFixture.skills(home).resolve("skills_state.json"),
                "{\"local_skills\":[{\"name\":\"x\"}],\"clawhub\":{\"other\":1},\"unknown\":true}");

        call("skills.clawhub.set_token", Map.of("token", "secret-token"));

        assertThat(ledger()).isEqualTo(new ObjectMapper().readTree("{\"local_skills\":[{\"name\":\"x\"}],"
                + "\"clawhub\":{\"other\":1,\"token\":\"secret-token\"},\"unknown\":true}"));
        try (var files = Files.list(OnlineFixture.skills(home))) {
            assertThat(files).hasSize(1);
        }
    }

    @Test
    void setToken_damagedLedger_failsAndLeavesItAlone() throws IOException {
        Files.createDirectories(OnlineFixture.skills(home));
        Path file = Files.writeString(OnlineFixture.skills(home).resolve("skills_state.json"), "{\"clawhub\": secret");

        assertThatThrownBy(() -> call("skills.clawhub.set_token", Map.of("token", "t")))
                .isInstanceOf(IOException.class).hasMessageNotContaining("secret").hasNoCause();

        assertThat(file).hasContent("{\"clawhub\": secret");
        assertThat(call("skills.clawhub.get_token", Map.of())).containsEntry("has_token", false);
    }

    @Test
    void search_withoutToken_skipsClawHubAndAsksTheHub() throws IOException {
        Map<String, Object> result = call("skills.online_search.search", Map.of("q", " report ", "limit", 90));

        assertThat(result).containsEntry("success", true).containsEntry("partial", false)
                .containsEntry("query", "report").containsEntry("cache", Map.of("hit", true));
        assertThat(result.get("sources")).isEqualTo(List.of(
                Map.of("source", "teamskillshub", "status", "success", "count", 1),
                Map.of("source", "clawhub", "status", "skipped", "count", 0, "detail_key", TOKEN_MISSING)));
        assertThat(cards(result)).singleElement().satisfies(card -> assertThat(card)
                .containsEntry("identifier", "a1").containsEntry("exact_match", true)
                .containsEntry("is_team_skill", true));
        assertThat(hubRequests).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("skills.teamskillshub.search");
            assertThat(request.userId()).isEqualTo("u1");
            assertThat(request.params()).containsEntry("q", "report").containsEntry("limit", 50)
                    .containsEntry("refresh", false);
        });
        assertThat(markets.calls).isEmpty();
    }

    @Test
    void search_withToken_mergesClawHub() throws IOException {
        call("skills.clawhub.set_token", Map.of("token", "chain-token-abcdef123456"));
        markets.on(SEARCH, () -> Map.of("results", List.of(Map.of("slug", "report-maker", "displayName",
                "Report maker", "summary", "s", "ownerHandle", "kim", "updatedAt", 5, "score", 99))));

        Map<String, Object> result = call("skills.online_search.search", Map.of("q", "report"));

        assertThat(cards(result)).extracting(card -> card.get("identifier")).containsExactly("a1", "report-maker");
        assertThat(cards(result).get(1)).containsEntry("owner_handle", "kim").containsEntry("updated_at", 5);
        assertThat(markets.calls).singleElement().satisfies(sent -> {
            assertThat(sent.headers()).containsEntry("Authorization", "Bearer chain-token-abcdef123456");
            assertThat(sent.policy().allowedHosts()).containsExactly("clawhub.ai");
            assertThat(sent.policy().isTlsVerified()).isTrue();
        });
    }

    @Test
    void search_oneMarketFails_isPartial() throws IOException {
        call("skills.clawhub.set_token", Map.of("token", "token-1"));
        markets.on(SEARCH, () -> {
            throw new HubFailure(HubFailure.REJECTED, "refused", 401, null);
        });

        Map<String, Object> result = call("skills.online_search.search", Map.of("q", "report"));

        assertThat(result).containsEntry("success", true).containsEntry("partial", true);
        assertThat(result.get("sources")).asList().last().isEqualTo(Map.of("source", "clawhub", "status", "error",
                "count", 0, "detail", "HTTP 401", "detail_key", "skills.clawhub.errors.httpError"));
    }

    @Test
    void search_hubBreaks_answersWithoutItsText() throws IOException {
        hubAnswer = request -> {
            throw new IllegalStateException("https://hub.example/?token=secret");
        };
        Map<String, Object> result = call("skills.online_search.search", Map.of("q", "report"));

        assertThat(result).containsEntry("success", false).containsEntry("partial", false)
                .containsEntry("items", List.of());
        assertThat(result.toString()).contains("status=error").doesNotContain("secret");
    }

    @Test
    void search_hubRefuses_showsItsReason() throws IOException {
        hubAnswer = request -> HandlerResult.fail("HUB", "no hub", Map.of("detail_key", "k"));
        assertThat(call("skills.online_search.search", Map.of("q", "report")).get("sources")).asList().first()
                .isEqualTo(Map.of("source", "teamskillshub", "status", "error", "count", 0, "detail", "no hub",
                        "detail_key", "k"));
    }

    @Test
    void search_slowMarket_isCutOffAtTheDeadline() throws IOException {
        methods.close();
        methods = methods(Duration.ofMillis(200));
        call("skills.clawhub.set_token", Map.of("token", "token-1"));
        CountDownLatch never = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        markets.on(SEARCH, () -> {
            try {
                never.await();
            } catch (InterruptedException ignored) {
                interrupted.countDown();
            }
            return Map.of();
        });

        Map<String, Object> result = call("skills.online_search.search", Map.of("q", "report"));

        assertThat(result).containsEntry("success", true).containsEntry("partial", true);
        assertThat(result.get("sources").toString()).contains("skills.onlineSearch.sourceTimeout");
        assertThat(interrupted).satisfies(latch -> latch.await());
    }

    @Test
    void search_wrongParameters_areRefused() throws IOException {
        assertThat(call("skills.online_search.search", Map.of("query", " "))).isEqualTo(Map.of("success", false,
                "partial", false, "items", List.of(), "sources", List.of(), "detail", "缺少参数: query"));
        assertThat(call("skills.online_search.search", Map.of("q", "x", "limit", "many")))
                .containsEntry("detail", "参数 limit 必须是整数");
        assertThat(hubRequests).isEmpty();
    }

    @Test
    void install_fromHub_forwardsKnownParameters() throws IOException {
        hubAnswer = request -> HandlerResult.fail("SKILL_NAME_CONFLICT", "taken");
        Map<String, Object> params = new HashMap<>(Map.of("identifier", "a1", "display_name", "D", "session_id", "s"));

        HandlerResult result = methods.answer(OnlineFixture.request("skills.online_search.install", params), store);

        assertThat(result.getCode()).isEqualTo("SKILL_NAME_CONFLICT");
        assertThat(hubRequests).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("skills.teamskillshub.install");
            assertThat(request.params()).isEqualTo(Map.of("asset_id", "a1", "force", false, "display_name", "D"));
        });
    }

    @Test
    void install_wrongRequest_isRefused() throws IOException {
        assertThat(call("skills.online_search.install", Map.of("source", "clawhub", "identifier", "demo")))
                .isEqualTo(Map.of("success", false, "detail", "未配置 ClawHub CLI token，请先配置", "detail_key",
                        TOKEN_MISSING));
        assertThat(call("skills.online_search.install", Map.of("source", "clawhub")))
                .containsEntry("detail", "缺少参数: identifier");
        assertThat(call("skills.online_search.install", Map.of("source", "npm", "identifier", "x")))
                .containsEntry("detail_key", "skills.onlineSearch.unsupportedSource");
    }

    @Test
    void clawHubInstall_isNamedAfterTheSlugAndRecorded() throws IOException {
        call("skills.clawhub.set_token", Map.of("token", "token-1"));
        markets.on("https://clawhub.ai/api/v1/download?slug=kim-weather&ownerHandle=kim",
                () -> OnlineFixture.zip("SKILL.md", OnlineFixture.manifest("weather")));

        Map<String, Object> result = call("skills.online_search.install", Map.of("source", "clawhub", "identifier",
                "kim-weather", "owner_handle", "kim"));

        assertThat(result).isEqualTo(Map.of("success", true, "skill", Map.of("name", "kim-weather", "display_name",
                "weather", "source", "clawhub")));
        assertThat(OnlineFixture.skills(home).resolve("kim-weather/SKILL.md")).exists();
        assertThat(store.localRecords()).singleElement().satisfies(entry -> assertThat(entry)
                .containsOnlyKeys("name", "display_name", "origin", "source", "installed_at")
                .containsEntry("name", "kim-weather").containsEntry("origin", "clawhub:kim/kim-weather"));
        assertThat(store.installations()).singleElement().satisfies(entry -> assertThat(entry)
                .containsOnlyKeys("name", "display_name", "marketplace", "commit", "source", "installed_at", "enabled")
                .containsEntry("marketplace", "clawhub"));
        assertThat(ledger().at("/clawhub/token").asText()).isEqualTo("token-1");
    }

    @Test
    void clawHubInstall_existingSkill_needsPermission() throws IOException {
        call("skills.clawhub.set_token", Map.of("token", "token-1"));
        String url = "https://clawhub.ai/api/v1/download?slug=weather";
        markets.on(url, () -> OnlineFixture.zip("w/SKILL.md", OnlineFixture.manifest("weather")));
        Map<String, Object> params = Map.of("slug", "weather", "display_name", "Weather");
        call("skills.clawhub.download", params);

        assertThat(call("skills.clawhub.download", params)).isEqualTo(Map.of("success", false, "detail",
                "技能 weather 已安装", "detail_key", "skills.clawhub.errors.skillAlreadyInstalled"));
        assertThat(markets.calls).hasSize(1);
        assertThat(call("skills.clawhub.download", Map.of("slug", "weather", "force", true)))
                .containsEntry("success", true);

        // Another package that declares the same name cannot be told apart by the agent.
        markets.on("https://clawhub.ai/api/v1/download?slug=other",
                () -> OnlineFixture.zip("SKILL.md", OnlineFixture.manifest("weather")));
        assertThat(call("skills.clawhub.download", Map.of("slug", "other", "force", true)))
                .isEqualTo(Map.of("success", false, "detail", "技能 weather 已安装"));
        assertThat(OnlineFixture.skills(home).resolve("other")).doesNotExist();
    }

    @Test
    void clawHubInstall_badPackageOrName_changesNothing() throws IOException {
        call("skills.clawhub.set_token", Map.of("token", "token-1"));
        String prefix = "https://clawhub.ai/api/v1/download?slug=";
        markets.on(prefix + "empty", () -> OnlineFixture.zip("README.md", new byte[1]));
        markets.on(prefix + "evil", () -> OnlineFixture.zip("../SKILL.md", OnlineFixture.manifest("evil")));
        Files.createDirectories(home.resolve("builtin/shipped"));

        assertThat(download("empty")).containsEntry("detail_key", "skills.clawhub.errors.skillMdNotFound");
        assertThat(download("evil")).containsEntry("code", "SKILL_UNSAFE_PATH");
        assertThat(download("gone")).containsEntry("detail", "HTTP 404")
                .containsEntry("detail_key", "skills.clawhub.errors.httpError");
        assertThat(download("shipped")).containsEntry("code", "SKILL_IS_BUILTIN");
        assertThat(download("../up")).containsEntry("detail", "invalid skill name: ../up");
        assertThat(download("Skills_State.json")).containsEntry("success", false);
        assertThat(store.names()).isEmpty();
        assertThat(store.installations()).isEmpty();
    }

    private Map<String, Object> download(String slug) throws IOException {
        return call("skills.clawhub.download", Map.of("slug", slug, "force", true));
    }

    @Test
    void clawHub_tokenNoHeaderCanHold_isNeverSentOrQuoted() throws IOException {
        call("skills.clawhub.set_token", Map.of("token", "令牌-geheim"));
        assertThat(call("skills.clawhub.search", Map.of("q", "x")).toString())
                .contains("success=false", "searchFailed").doesNotContain("geheim");
        assertThat(download("x").toString()).contains("downloadFailed").doesNotContain("geheim");
        assertThat(markets.calls).isEmpty();
    }

    @Test
    void skillNetInstall_ofATenant_neverSendsTheTokenOfTheOperator() throws IOException {
        environment.put("GITHUB_TOKEN", "ghp_operator");
        markets.on("https://api.github.com/repos/o/r/contents/demo?ref=main",
                () -> List.of(Map.of("type", "file", "path", "demo/SKILL.md")));
        markets.on("https://raw.githubusercontent.com/o/r/main/demo/SKILL.md", () -> OnlineFixture.manifest("demo"));
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("g", "b", "u");
        String url = "https://github.com/o/r/tree/main/demo";

        for (E2ARequestContext.TenantIdentity identity : new E2ARequestContext.TenantIdentity[] {tenant, null}) {
            for (E2ARequestContext request : List.of(
                    skillNetInstall("skills.skillnet.install", Map.of("url", url, "force", true), identity),
                    skillNetInstall("skills.online_search.install",
                            Map.of("source", "skillnet", "identifier", url, "force", true), identity))) {
                markets.calls.clear();
                Object id = methods.answer(request, store).getResult().get("install_id");
                Map<String, Object> question = Map.of("install_id", id);
                await().until(() -> "done".equals(call("skills.skillnet.install_status", question).get("status")));

                assertThat(markets.calls).hasSize(2).allSatisfy(sent -> assertThat(
                        sent.headers().containsKey("Authorization")).isEqualTo(identity == null));
            }
        }
    }

    private static E2ARequestContext skillNetInstall(String method, Map<String, Object> params,
            E2ARequestContext.TenantIdentity identity) {
        return new E2ARequestContext(method, params, "s1", "r1", "u1", "web", false, null, identity);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> cards(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("items");
    }

    /** What the hub answers. */
    @FunctionalInterface
    private interface HubAnswer {
        /**
         * Answers one request.
         *
         * @param request the request the hub receives
         * @return the answer of the hub
         * @throws SkillPackageException when the hub refuses a package
         */
        HandlerResult to(E2ARequestContext request) throws SkillPackageException;
    }
}
