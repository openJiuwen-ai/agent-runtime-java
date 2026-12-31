/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Merges the results of several markets into one ranked list.
 *
 * <p>A result counts {@code 1 / (60 + rank)} for each market that found it: reciprocal rank fusion, G. V. Cormack,
 * C. L. A. Clarke, S. Buettcher, SIGIR 2009, <a href="https://doi.org/10.1145/1571941.1572114">DOI</a> (peer-reviewed,
 * unverified).
 *
 * @since 2026-12-28
 */
final class OnlineSearchResults {
    /** Name of SwarmSkills Hub in requests, answers and records. */
    static final String TEAM_HUB = "teamskillshub";

    /** Order of the markets in answers. */
    static final List<String> ORDER = List.of(SkillNetMarket.SOURCE, TEAM_HUB, ClawHubMarket.SOURCE);

    private static final Logger log = LoggerFactory.getLogger(OnlineSearchResults.class);
    private static final int RANK_OFFSET = 60;
    private static final Pattern URL = Pattern.compile("(https?)://([^/?#]+)([^?#;]*).*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final String SOURCE = "source";
    private static final String NAME = "name";
    private static final String DISPLAY_NAME = "display_name";
    private static final String DESCRIPTION = "description";
    private static final String IDENTIFIER = "identifier";
    private static final String NATIVE_SCORE = "native_score";
    private static final String SOURCE_RANK = "source_rank";
    private static final String FUSION_SCORE = "fusion_score";
    private static final String MATCHED_SOURCES = "matched_sources";
    private static final String OWNER_HANDLE = "owner_handle";

    private OnlineSearchResults() {
    }

    /**
     * Merges and ranks.
     *
     * @param query text the user searched for
     * @param found results by market, best first
     * @param limit most results to return
     * @return the cards of the WebUI
     */
    static List<Map<String, Object>> merge(String query, Map<String, List<?>> found, int limit) {
        Map<String, Map<String, Object>> byIdentity = new LinkedHashMap<>();
        for (String source : ORDER) {
            int rank = 0;
            for (Object element : found.getOrDefault(source, List.of())) {
                rank++;
                if (element instanceof Map<?, ?> raw && isKnownType(source, raw)) {
                    addCard(byIdentity, source, card(source, raw, rank));
                }
            }
        }
        List<Map<String, Object>> cards = foldEqualCards(byIdentity.values());
        String wanted = folded(query.strip());
        for (Map<String, Object> card : cards) {
            card.put("exact_match", List.of(NAME, DISPLAY_NAME, IDENTIFIER).stream()
                    .anyMatch(key -> wanted.equals(folded(text(card, key)))));
            card.put("matched_source_count", (int) matches(card).stream().map(match -> match.get(SOURCE)).distinct()
                    .count());
        }
        cards.sort(Comparator.comparing((Map<String, Object> card) -> !Boolean.TRUE.equals(card.get("exact_match")))
                .thenComparing(card -> -number(card, FUSION_SCORE))
                .thenComparing(card -> -number(card, "matched_source_count"))
                .thenComparing(card -> number(card, SOURCE_RANK))
                .thenComparing(card -> ORDER.indexOf(text(card, SOURCE)))
                .thenComparing(card -> text(card, IDENTIFIER)));
        return new ArrayList<>(cards.subList(0, Math.min(limit, cards.size())));
    }

    private static void addCard(Map<String, Map<String, Object>> byIdentity, String source, Map<String, Object> card) {
        String identifier = text(card, IDENTIFIER).isEmpty() ? text(card, NAME) : text(card, IDENTIFIER);
        if (!identifier.isEmpty()) {
            byIdentity.merge(identity(source, identifier), card, (known, other) -> join(known, other,
                    isBetterResult(other, known)));
        }
    }

    /**
     * Two cards that look the same to the user become one, whatever market they come from.
     *
     * @param cards the cards of all markets, each result once
     * @return the merged cards, followed by those without a title or a description, which are never merged
     */
    private static List<Map<String, Object>> foldEqualCards(Iterable<Map<String, Object>> cards) {
        Map<List<String>, Map<String, Object>> byLook = new LinkedHashMap<>();
        List<Map<String, Object>> others = new ArrayList<>();
        for (Map<String, Object> card : cards) {
            String title = text(card, DISPLAY_NAME).isEmpty() ? text(card, NAME) : text(card, DISPLAY_NAME);
            if (title.isEmpty() || text(card, DESCRIPTION).isEmpty()) {
                others.add(card);
            } else {
                byLook.merge(List.of(folded(title), folded(text(card, DESCRIPTION))), card, (known, other) ->
                        join(known, other, isBetterCard(other, known)));
            }
        }
        List<Map<String, Object>> result = new ArrayList<>(byLook.values());
        result.addAll(others);
        return result;
    }

    private static boolean isKnownType(String source, Map<?, ?> raw) {
        if (!TEAM_HUB.equals(source) || raw.get("is_team_skill") instanceof Boolean) {
            return true;
        }
        String type = folded(OnlineParams.text(raw, "plugin_type"));
        if (HubValues.TEAM_TYPES.contains(type) || HubValues.SINGLE_TYPES.contains(type)) {
            return true;
        }
        log.warn("A search result of an unknown type is left out, source={}", source);
        return false;
    }

    private static Map<String, Object> card(String source, Map<?, ?> raw, int rank) {
        String identifier;
        String name;
        if (TEAM_HUB.equals(source)) {
            identifier = OnlineParams.text(raw, "asset_id", IDENTIFIER);
            name = OnlineParams.text(raw, NAME);
            name = name.isEmpty() ? identifier : name;
        } else if (ClawHubMarket.SOURCE.equals(source)) {
            identifier = OnlineParams.text(raw, "slug");
            name = OnlineParams.text(raw, "slug", NAME);
        } else {
            identifier = OnlineParams.text(raw, "skill_url", "url");
            name = OnlineParams.text(raw, "skill_name", NAME);
        }
        String displayName = OnlineParams.text(raw, DISPLAY_NAME);
        Map<String, Object> card = new LinkedHashMap<>();
        card.put(SOURCE, source);
        card.put(NAME, name);
        card.put(DISPLAY_NAME, displayName.isEmpty() ? name : displayName);
        putDescription(card, source, raw, identifier);
        card.put(SOURCE_RANK, rank);
        card.put(FUSION_SCORE, 1.0 / (RANK_OFFSET + rank));
        Map<String, Object> match = new LinkedHashMap<>();
        match.put(SOURCE, source);
        match.put(IDENTIFIER, identifier);
        match.put(SOURCE_RANK, rank);
        card.put(MATCHED_SOURCES, List.of(match));
        if (ClawHubMarket.SOURCE.equals(source)) {
            // The download needs the owner when several publish the same slug.
            String owner = OnlineParams.text(raw, OWNER_HANDLE);
            card.put(OWNER_HANDLE, owner);
            if (!owner.isEmpty()) {
                match.put(OWNER_HANDLE, owner);
            }
        }
        if (TEAM_HUB.equals(source) && "skillpack".equals(raw.get("skill_type"))) {
            card.put("skill_type", "skillpack");
        }
        return card;
    }

    private static void putDescription(Map<String, Object> card, String source, Map<?, ?> raw, String identifier) {
        boolean isHub = TEAM_HUB.equals(source);
        boolean isClawHub = ClawHubMarket.SOURCE.equals(source);
        card.put(DESCRIPTION, isHub ? OnlineParams.text(raw, "summary", DESCRIPTION)
                : isClawHub ? OnlineParams.text(raw, "summary")
                : OnlineParams.text(raw, "skill_description", DESCRIPTION));
        card.put(IDENTIFIER, identifier);
        card.put("version", isHub ? OnlineParams.text(raw, "version", "latest_version")
                : isClawHub ? OnlineParams.text(raw, "version") : "");
        card.put("author", isHub ? OnlineParams.text(raw, "author", "publisher_name")
                : OnlineParams.text(raw, isClawHub ? OWNER_HANDLE : "author"));
        card.put("is_team_skill", isHub && isTeamSkill(raw));
        card.put(NATIVE_SCORE, isHub ? firstOf(raw, NATIVE_SCORE, "install_count")
                : isClawHub ? raw.get("score") : firstOf(raw, "score", "stars"));
        card.put("category", isHub ? OnlineParams.text(raw, "category", "category_name")
                : isClawHub ? "" : OnlineParams.text(raw, "category"));
        card.put("updated_at", updatedAt(source, raw));
    }

    private static boolean isTeamSkill(Map<?, ?> raw) {
        return raw.get("is_team_skill") instanceof Boolean isTeamSkill ? isTeamSkill
                : HubValues.TEAM_TYPES.contains(folded(OnlineParams.text(raw, "plugin_type")));
    }

    private static Object updatedAt(String source, Map<?, ?> raw) {
        if (SkillNetMarket.SOURCE.equals(source)) {
            return 0;
        }
        if (OnlineParams.isGiven(raw.get("updated_at"))) {
            return raw.get("updated_at");
        }
        return TEAM_HUB.equals(source) && OnlineParams.isGiven(raw.get("update_time")) ? raw.get("update_time") : 0;
    }

    private static Object firstOf(Map<?, ?> raw, String key, String other) {
        return raw.get(key) == null ? raw.get(other) : raw.get(key);
    }

    /**
     * Results are the same only within one market: the same name elsewhere may be another skill.
     *
     * @param source market that found the result
     * @param identifier address, slug or asset id of the result
     * @return a key that is equal for two results of the market that mean the same skill
     */
    private static String identity(String source, String identifier) {
        Matcher url = URL.matcher(identifier);
        if (!url.matches()) {
            return source + ":" + folded(identifier);
        }
        String host = url.group(2).toLowerCase(Locale.ROOT);
        String scheme = "github.com".equals(host.replaceAll("^.*@|:\\d*$", "")) ? "https"
                : url.group(1).toLowerCase(Locale.ROOT);
        return source + ":url:" + scheme + "://" + host + url.group(3).replaceAll("/+$", "");
    }

    private static Map<String, Object> join(Map<String, Object> known, Map<String, Object> other,
            boolean isOtherBetter) {
        double score = number(known, FUSION_SCORE) + number(other, FUSION_SCORE);
        List<Map<?, ?>> matches = new ArrayList<>(matches(known));
        matches.addAll(matches(other));
        int rank = (int) Math.min(number(known, SOURCE_RANK), number(other, SOURCE_RANK));
        Map<String, Object> winner = isOtherBetter ? other : known;
        winner.put(FUSION_SCORE, score);
        winner.put(MATCHED_SOURCES, matches);
        winner.put(SOURCE_RANK, rank);
        return winner;
    }

    private static boolean isBetterCard(Map<String, Object> candidate, Map<String, Object> known) {
        int order = Double.compare(number(candidate, FUSION_SCORE), number(known, FUSION_SCORE));
        return order == 0 ? isBetterResult(candidate, known) : order > 0;
    }

    private static boolean isBetterResult(Map<String, Object> candidate, Map<String, Object> known) {
        int order = Double.compare(number(known, SOURCE_RANK), number(candidate, SOURCE_RANK));
        return order == 0 ? number(candidate, NATIVE_SCORE) > number(known, NATIVE_SCORE) : order > 0;
    }

    private static List<Map<?, ?>> matches(Map<String, Object> card) {
        List<Map<?, ?>> result = new ArrayList<>();
        if (card.get(MATCHED_SOURCES) instanceof List<?> matches) {
            matches.forEach(match -> result.add((Map<?, ?>) match));
        }
        return result;
    }

    private static double number(Map<String, Object> card, String key) {
        return OnlineParams.decimal(card.get(key)).orElse(Double.NEGATIVE_INFINITY);
    }

    private static String text(Map<String, Object> card, String key) {
        return String.valueOf(card.get(key));
    }

    /**
     * Compares without case, also for letters whose lower case differs from that of their upper case.
     *
     * @param text the text
     * @return the text in the form to compare
     */
    private static String folded(String text) {
        return text.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }
}
