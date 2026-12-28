/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Covers how results of several markets become one list.
 *
 * @since 2026-12-28
 */
class OnlineSearchResultsTest {
    private static Map<String, Object> hub(String id, String name, String summary) {
        return Map.of("asset_id", id, "name", name, "summary", summary, "plugin_type", "skill");
    }

    private static Map<String, Object> claw(String slug, String owner, String summary) {
        return Map.of("slug", slug, "display_name", slug, "summary", summary, "owner_handle", owner);
    }

    @Test
    void merge_cardOfTheHub_hasEveryField() {
        assertThat(OnlineSearchResults.merge("x", Map.of("teamskillshub", List.of(Map.of("asset_id", "a", "name", "n",
                "latest_version", "2", "publisher_name", "p", "install_count", 7, "category_name", "c", "update_time",
                "t", "plugin_type", "SkillPack", "skill_type", "skillpack"))), 5)).containsExactly(Map.ofEntries(
                        Map.entry("source", "teamskillshub"), Map.entry("name", "n"), Map.entry("display_name", "n"),
                        Map.entry("description", ""), Map.entry("identifier", "a"), Map.entry("version", "2"),
                        Map.entry("author", "p"), Map.entry("is_team_skill", false), Map.entry("native_score", 7),
                        Map.entry("category", "c"), Map.entry("updated_at", "t"), Map.entry("source_rank", 1),
                        Map.entry("fusion_score", 0.01639344262295082), Map.entry("skill_type", "skillpack"),
                        Map.entry("matched_sources", List.of(Map.of("source", "teamskillshub", "identifier", "a",
                                "source_rank", 1))), Map.entry("exact_match", false),
                        Map.entry("matched_source_count", 1)));
    }

    @Test
    void merge_exactMatchThenScore_decidesTheOrder() {
        List<Map<String, Object>> cards = OnlineSearchResults.merge("Third", Map.of("teamskillshub",
                List.of(hub("1", "first", "a"), hub("2", "second", "b"), hub("3", "third", "c")), "clawhub",
                List.of(claw("other", "o", "d"))), 3);

        assertThat(cards).extracting(card -> card.get("name")).containsExactly("third", "first", "other");
    }

    @Test
    void merge_sameSlugOfTwoPublishers_keepsTheBetterOne() {
        List<Map<String, Object>> cards = OnlineSearchResults.merge("x", Map.of("clawhub",
                List.of(claw("Weather", "kim", "a"), claw("weather", "lee", "b"))), 5);

        assertThat(cards).singleElement().satisfies(card -> {
            assertThat(card).containsEntry("owner_handle", "kim").containsEntry("source_rank", 1)
                    .containsEntry("matched_source_count", 1).containsEntry("fusion_score", 0.03252247488101534);
            assertThat(card.get("matched_sources")).asList().hasSize(2);
        });
    }

    @Test
    void merge_cardsThatLookTheSame_becomeOneAcrossMarkets() {
        List<Map<String, Object>> cards = OnlineSearchResults.merge("x", Map.of("teamskillshub",
                List.of(hub("1", "Report", "Writes")), "clawhub", List.of(claw("report", "kim", "writes"))), 5);

        assertThat(cards).singleElement().satisfies(card -> assertThat(card).containsEntry("source", "teamskillshub")
                .containsEntry("matched_source_count", 2));
    }

    @Test
    void merge_unknownOrNamelessResults_areLeftOut() {
        assertThat(OnlineSearchResults.merge("x", Map.of("teamskillshub", List.of(Map.of("asset_id", "1",
                "plugin_type", "theme"), Map.of("plugin_type", "skill"), "text")), 5)).isEmpty();
    }

    @Test
    void merge_gitHubAddresses_ignoreSchemeAndTrailingSlash() {
        assertThat(OnlineSearchResults.merge("x", Map.of("skillnet", List.of(
                Map.of("skill_name", "a", "skill_url", "http://GitHub.com/o/r/tree/main/a/", "stars", 1),
                Map.of("skill_name", "a", "skill_url", "https://github.com/o/r/tree/main/a", "stars", 9))), 5))
                .singleElement().satisfies(card -> assertThat(card).containsEntry("native_score", 1));
    }
}
