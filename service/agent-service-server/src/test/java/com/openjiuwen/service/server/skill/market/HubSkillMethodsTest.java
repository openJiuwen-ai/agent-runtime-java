/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the reading RPCs of the skill market.
 *
 * @since 2026-12-28
 */
class HubSkillMethodsTest {

    private static final String RECOMMEND = "skills.swarmskillshub.recommend";
    private static final String DETAIL = "skills.swarmskillshub.detail";
    private static final String SEARCH = "skills.teamskillshub.search";
    private static final String VERSION_PATH = "/api/v1/plugins/asset-1/versions/1.0.0";

    @TempDir
    private Path home;
    private FakeHub hub;

    @BeforeEach
    void createHub() {
        hub = new FakeHub(home);
    }

    private Map<String, Object> call(String method, Map<String, Object> params) {
        return hub.call(method, params).getResult();
    }

    private static Map<String, Object> asset(String type) {
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("asset_id", FakeHub.ASSET);
        asset.put("name", "team");
        asset.put("display_name", "Team");
        asset.put("short_desc", "About");
        asset.put("latest_version", "1.0.0");
        asset.put("public_latest_version", null);
        asset.put("plugin_type", type);
        asset.put("publisher_name", "someone");
        asset.put("category_id", "lifestyle-health");
        asset.put("tags", null);
        asset.put("install_count", 3000);
        asset.put("like_count", 3);
        asset.put("average_rating", 8.0);
        asset.put("create_time", 1776962729518L);
        asset.put("update_time", 1782547644925L);
        asset.put("score", 0.5);
        asset.put("icon_uri", "https://icons.example/a.png?signature=x");
        asset.put("moderation_status", "APPROVED");
        return asset;
    }

    private static Map<?, ?> card(Map<String, Object> answer) {
        return (Map<?, ?>) ((List<?>) answer.get("skills")).get(0);
    }

    private static Object state(Map<String, Object> answer, String key) {
        return ((Map<?, ?>) answer.get("cache")).get(key);
    }

    @Test
    void info_knownVersion_returnsWhatTheHubSays() {
        hub.offer("1.0.0");

        assertThat(call("skills.teamskillshub.info", Map.of("asset_id", FakeHub.ASSET, "version", "1.0.0")))
                .containsEntry("success", true).containsEntry("asset_id", FakeHub.ASSET)
                .containsEntry("version", "1.0.0").containsKey("data");
        assertThat(call("skills.teamskillshub.info", Map.of("asset_id", FakeHub.ASSET)))
                .containsEntry("success", false).containsEntry("detail", "缺少参数: version");
        assertThat(call("skills.teamskillshub.info", Map.of("asset_id", "other", "version", "1")))
                .containsEntry("detail", "Team Skills Hub API 错误 HTTP 404");
    }

    @Test
    void search_withFilters_mapsCardsAndDropsOtherTypes() {
        hub.answers.put("/api/v1/plugins", Map.of("items",
                List.of(asset("SwarmSkill"), asset("mcp"), "damaged", asset("skill"))));

        Map<String, Object> answer = call(SEARCH, Map.of("q", " word ", "limit", "500", "skill_type", "skill",
                "author", "someone", "desc", false));

        assertThat(hub.requests).containsExactly("/api/v1/plugins {desc=false, order_by=install_count, page=1, "
                + "page_size=100, plugin_type=skill, publisher_name=someone, search_keyword=word}");
        assertThat(answer).containsEntry("success", true).containsEntry("query", "word").containsEntry("count", 2)
                .doesNotContainKey("cache");
        assertThat(card(answer)).isEqualTo(Map.ofEntries(Map.entry("asset_id", FakeHub.ASSET),
                Map.entry("name", "team"), Map.entry("display_name", "Team"), Map.entry("summary", "About"),
                Map.entry("version", "1.0.0"), Map.entry("author", "someone"), Map.entry("category", ""),
                Map.entry("native_score", 3000), Map.entry("updated_at", 1782547644925L),
                Map.entry("plugin_type", "swarmskill"), Map.entry("is_team_skill", true),
                // As in Python the hint compares the type as the hub spells it.
                Map.entry("skill_type", "skill")));
    }

    @Test
    void search_wrongNumberOrFailingHub_answersFailure() {
        assertThat(call(SEARCH, Map.of("page_size", "many"))).containsEntry("detail", "参数 page_size 必须是整数");
        assertThat(call(SEARCH, Map.of("page", "first"))).containsEntry("detail", "参数 page 必须是整数");
        assertThat(call(SEARCH, Map.of())).containsEntry("success", false)
                .containsEntry("detail_key", "skills.teamskillshub.errors.searchFailed");
    }

    @Test
    void search_preferCache_loadsInTheBackground() {
        hub.answers.put("/api/v1/plugins", Map.of("items", List.of(asset("skill"))));
        Map<String, Object> params = Map.of("q", "word", "cache_mode", "prefer_cache");

        assertThat(call(SEARCH, params)).containsEntry("count", 0).containsEntry("query", "word");
        hub.runBackground();
        assertThat(call(SEARCH, params)).containsEntry("count", 1).containsEntry("complete", true);
    }

    @Test
    void recommend_direct_mapsEveryField() {
        hub.answers.put("recommend", Map.of("source", "topk_install", "items",
                List.of(Map.of("name", "without id"), asset("swarmskill"), asset("skill"))));

        Map<String, Object> answer = call(RECOMMEND, Map.of("top_k", 1, "plugin_type", "TeamSkills, swarmskill,skill",
                "category_id", "lifestyle-health"));

        assertThat(hub.requests).containsExactly("recommend {user_id=, request_id=, top_k=1, "
                + "category_id=lifestyle-health, plugin_type=swarmskill,skill}");
        assertThat(answer).containsOnlyKeys("success", "request_id", "user_id", "source", "category_id", "plugin_type",
                "count", "skills", "items").containsEntry("count", 1).containsEntry("source", "topk_install");
        assertThat(answer.get("items")).isEqualTo(answer.get("skills"));
        assertThat(card(answer).keySet()).map(Object::toString).containsExactlyInAnyOrder("asset_id", "name",
                "display_name", "summary", "short_desc", "version", "latest_version", "updated_at", "plugin_type",
                "skill_type", "tags", "score", "publisher_name", "author", "install_count", "like_count", "view_count",
                "icon_uri", "category_id", "category_name");
        assertThat(card(answer).get("plugin_type")).isEqualTo("swarmskill");
        assertThat(card(answer).get("skill_type")).isEqualTo("swarm_skill");
        assertThat(card(answer).get("tags")).isEqualTo(List.of());
    }

    @Test
    void recommend_failure_hasTranslationKey() {
        assertThat(call(RECOMMEND, Map.of("top_k", "x"))).containsEntry("detail", "参数 top_k 必须是整数")
                .containsEntry("detail_key", "skills.swarmskillshub.errors.recommendFailed");
        assertThat(call(RECOMMEND, Map.of())).containsEntry("success", false)
                .containsEntry("detail_key", "skills.swarmskillshub.errors.recommendFailed").doesNotContainKey("code");
    }

    @Test
    void recommend_preferCache_goesFromMissToFreshToStale() {
        hub.answers.put("recommend", Map.of("items", List.of(asset("skill"))));
        Map<String, Object> params = Map.of("top_k", 6, "plugin_type", "skill", "cache_mode", "prefer_cache");

        Map<String, Object> miss = call(RECOMMEND, params);
        assertThat(miss).containsEntry("success", true).containsEntry("count", 0);
        assertThat(state(miss, "state")).isEqualTo("miss");
        assertThat(state(miss, "refreshing")).isEqualTo(true);
        call(RECOMMEND, params);
        assertThat(hub.background).as("one load for two requests").hasSize(1);

        hub.runBackground();
        Map<String, Object> fresh = call(RECOMMEND, params);
        assertThat(state(fresh, "state")).isEqualTo("fresh");
        assertThat(state(fresh, "refreshing")).isEqualTo(false);
        assertThat(card(fresh).get("icon_uri").toString()).contains("signature");

        // The signed address of the icon has expired by now.
        hub.now += 601_000;
        Map<String, Object> stale = call(RECOMMEND, params);
        assertThat(state(stale, "state")).isEqualTo("stale");
        assertThat(state(stale, "refreshing")).isEqualTo(true);
        assertThat(card(stale).get("icon_uri")).isEqualTo("");
        assertThat(card(stale).get("category_id")).isEqualTo("lifestyle-health");
    }

    @Test
    void recommend_preferCacheWithFailingHub_waitsBeforeTheNextTry() {
        Map<String, Object> params = Map.of("cache_mode", "prefer_cache");
        call(RECOMMEND, params);
        hub.runBackground();

        Map<String, Object> failed = call(RECOMMEND, params);
        assertThat(state(failed, "state")).isEqualTo("error");
        assertThat(state(failed, "error")).isEqualTo("refresh_failed");
        assertThat(hub.background).isEmpty();

        hub.now += 5_000;
        hub.answers.put("recommend", Map.of("items", List.of(asset("skill"))));
        call(RECOMMEND, params);
        hub.runBackground();
        assertThat(state(call(RECOMMEND, params), "state")).isEqualTo("fresh");
    }

    @Test
    void recommend_preferCacheForOnePerson_isNotSharedWithOthers() {
        hub.answers.put("recommend", Map.of("items", List.of(asset("skill"))));

        // Without a session there is no safe key, so the hub is asked directly.
        assertThat(call(RECOMMEND, Map.of("cache_mode", "prefer_cache", "token", "one"))).containsEntry("count", 1)
                .doesNotContainKey("cache");

        call(RECOMMEND, personal("one", "s1"));
        hub.runBackground();
        assertThat(call(RECOMMEND, personal("one", "s1"))).containsEntry("count", 1);
        assertThat(call(RECOMMEND, personal("two", "s1"))).containsEntry("count", 0);
        assertThat(call(RECOMMEND, personal("one", "s2"))).containsEntry("count", 0);
    }

    private static Map<String, Object> personal(String token, String session) {
        return Map.of("cache_mode", "prefer_cache", "token", token, "session_id", session);
    }

    private Map<String, Object> offerDetails() {
        Map<String, Object> details = asset("swarmskill");
        details.put("version", "1.0.0");
        details.put("detail_desc", "Text");
        details.put("file_path", "internal");
        hub.answers.put("/api/v1/plugins", Map.of("items", List.of(asset("swarmskill"))));
        hub.answers.put(VERSION_PATH, details);
        return details;
    }

    @Test
    void detail_knownAsset_returnsExactlyTheAllowedFields() {
        offerDetails();

        Map<String, Object> answer = call(DETAIL, Map.of("asset_id", FakeHub.ASSET));

        assertThat(answer).containsEntry("success", true).containsEntry("asset_id", FakeHub.ASSET)
                .containsEntry("version", "1.0.0");
        Map<?, ?> data = (Map<?, ?>) answer.get("data");
        assertThat(data.keySet()).map(Object::toString).containsExactlyInAnyOrder("asset_id", "version", "asset_type",
                "plugin_type", "name", "display_name", "short_desc", "detail_desc", "icon_uri", "publisher_id",
                "publisher_name", "tags", "category_id", "category_name", "certification", "changelog",
                "install_count", "view_count", "like_count", "star_count", "review_count", "average_rating",
                "create_time", "update_time", "review_summary", "review_sections");
        assertThat(data.get("tags")).isEqualTo(List.of());
        assertThat(data.get("like_count")).isEqualTo(3L);
        assertThat(data.get("average_rating")).isEqualTo(8.0);
        assertThat(data.get("changelog")).isNull();
        assertThat(hub.requests).hasSize(2);
    }

    @Test
    void detail_withoutText_takesItFromThePackage() {
        offerDetails().put("detail_desc", null);
        hub.offer("1.0.0", "README.md", "outer", "team/SKILL.md", FakeHub.document("team"), "team/docs/readme.md",
                "inner");
        assertThat(description()).isEqualTo("inner");

        hub.archive = FakeHub.zip("README.md", "outer", "team/SKILL.md", FakeHub.document("team"));
        assertThat(description()).isEqualTo("outer");

        hub.archive = FakeHub.zip("team/SKILL.md", FakeHub.document("team"), "team/README.md", " ");
        assertThat(description()).isEqualTo("Body of team");

        hub.archive = FakeHub.zip("README.md", "\uD83D\uDE00".repeat(HubPackage.MAX_DESCRIPTION + 1));
        assertThat(description()).isEqualTo("\uD83D\uDE00".repeat(HubPackage.MAX_DESCRIPTION));

        hub.archive = new byte[] {1, 2, 3};
        assertThat(description()).isEqualTo("");
        hub.downloadFailure = new HubFailure(HubFailure.TOO_LARGE, "large", 0, null);
        assertThat(description()).isEqualTo("");
    }

    private Object description() {
        return ((Map<?, ?>) call(DETAIL, Map.of("asset_id", FakeHub.ASSET)).get("data")).get("detail_desc");
    }

    @Test
    void detail_unknownAssetOrVersion_isNotFound() {
        hub.answers.put("/api/v1/plugins", Map.of("items", List.of()));
        assertDetailFailure("SKILLHUB_DETAIL_NOT_FOUND", "detailNotFound", "SkillHub 资产不存在");

        hub.answers.put("/api/v1/plugins", Map.of("items", List.of(Map.of("asset_id", FakeHub.ASSET))));
        assertDetailFailure("SKILLHUB_DETAIL_NOT_FOUND", "detailNotFound", "SkillHub 资产无公开版本");

        offerDetails();
        hub.answers.remove(VERSION_PATH);
        assertDetailFailure("SKILLHUB_DETAIL_NOT_FOUND", "detailNotFound", "SkillHub 资源不存在");
    }

    @Test
    void detail_unusableAnswer_isFailed() {
        assertDetailFailure("SKILLHUB_DETAIL_FAILED", "detailFailed", "SkillHub 详情请求失败");
        hub.answers.put("/api/v1/plugins", Map.of());
        assertDetailFailure("SKILLHUB_DETAIL_FAILED", "detailFailed", "SkillHub 资产列表响应格式错误");
        offerDetails().put("version", "9");
        assertDetailFailure("SKILLHUB_DETAIL_FAILED", "detailFailed", "SkillHub 版本详情与解析结果不一致");
        assertThat(call(DETAIL, Map.of("asset_id", "../x"))).containsEntry("detail", "asset_id 无效")
                .containsEntry("code", "SKILLHUB_DETAIL_FAILED");
    }

    private void assertDetailFailure(String code, String key, String detail) {
        assertThat(call(DETAIL, Map.of("asset_id", FakeHub.ASSET))).containsEntry("success", false)
                .containsEntry("code", code).containsEntry("detail", detail)
                .containsEntry("detail_key", "skills.swarmskillshub.errors." + key);
    }

    @Test
    void anyMethod_marketOfTheRequest_countsInThePersonalEditionOnly() {
        Map<String, Object> params = Map.of("query", "pdf", "asset_id", FakeHub.ASSET, "version", "1.0.0", "market_url",
                "https://other.example");

        for (String method : List.of("skills.teamskillshub.info", "skills.teamskillshub.search",
                "skills.teamskillshub.install", "skills.swarmskillshub.recommend")) {
            hub.markets.clear();
            hub.call(method, params);
            assertThat(hub.markets).as(method).contains("https://other.example");

            hub.markets.clear();
            hub.call(method, params, new E2ARequestContext.TenantIdentity("group", "bot", "user"));
            assertThat(hub.markets).as(method).isNotEmpty().containsOnly("");
        }
    }
}
