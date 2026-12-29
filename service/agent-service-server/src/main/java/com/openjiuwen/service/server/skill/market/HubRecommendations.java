/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * The recommendations on the first page of the skill market.
 *
 * @since 2026-12-28
 */
final class HubRecommendations {
    private static final Logger log = LoggerFactory.getLogger(HubRecommendations.class);
    private static final String FAILED = "skills.swarmskillshub.errors.recommendFailed";
    private static final int MAX_CARDS = 500;
    private static final String PLUGIN_TYPE = "plugin_type";
    private static final String CATEGORY = "category_id";
    private static final String USER = "user_id";
    private static final String REQUEST = "request_id";
    private static final String TIMESTAMP = "timestamp";
    private static final String ICON = "icon_uri";

    private final HubApi hub;
    private final HubCatalogCache cache;

    /**
     * Creates the recommendations.
     *
     * @param hub the configured hub
     * @param cache remembers the lists
     */
    HubRecommendations(HubApi hub, HubCatalogCache cache) {
        this.hub = hub;
        this.cache = cache;
    }

    /**
     * Answers {@code skills.swarmskillshub.recommend}.
     *
     * @param params parameters of the request
     * @return the payload
     */
    Map<String, Object> answer(Map<String, Object> params) {
        OptionalLong requested = HubValues.integer(params.getOrDefault("top_k", params.getOrDefault("limit", 10)));
        if (requested.isEmpty()) {
            return HubValues.failure("参数 top_k 必须是整数", FAILED, null);
        }
        int size = (int) Math.max(1, Math.min(requested.getAsLong(), MAX_CARDS));
        String token = HubValues.text(params, "token");
        String systemToken = HubValues.text(params, "system_token");
        try {
            HubApi market = hub.at(HubValues.text(params, "market_url"));
            Map<String, String> credentials = market.credentials(token, systemToken);
            Map<String, Object> body = body(params, size);
            Supplier<Map<String, Object>> loader = () -> load(market, body, credentials, size);
            Map<String, Object> own = new LinkedHashMap<>();
            for (String name : List.of(USER, REQUEST, TIMESTAMP, "publisher_id")) {
                if (!HubValues.text(params, name).isEmpty()) {
                    own.put(name, HubValues.text(params, name));
                }
            }
            boolean isOwn = !own.isEmpty() || !token.isEmpty() || !systemToken.isEmpty();
            String session = HubValues.firstText(params, "_session_id", "session_id");
            if (!"prefer_cache".equals(params.get("cache_mode")) || isOwn && session.isEmpty()) {
                return loader.get();
            }
            String key = HubCatalogCache.key(List.of(market.baseUrl(), "recommend", size, body.get(CATEGORY),
                    body.getOrDefault(PLUGIN_TYPE, ""), credentials, isOwn ? List.of(session, own) : ""));
            HubCatalogCache.Known known = cache.read(key, isOwn || !credentials.isEmpty(),
                    Boolean.TRUE.equals(params.get("refresh")), loader);
            Map<String, Object> answer = known.answer(nothing());
            if (!known.isNew()) {
                removeIcons(answer);
            }
            return answer;
        } catch (HubFailure failure) {
            log.warn("Hub recommendations failed, code={} status={}", failure.code(), failure.status());
            return HubValues.failure(failure.getMessage(), FAILED, null);
        }
    }

    private static Map<String, Object> nothing() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("skills", List.of());
        result.put("items", List.of());
        result.put("count", 0);
        return result;
    }

    /**
     * The hub signs the address of an icon for about a quarter of an hour, so an old one would not load.
     *
     * @param answer answer with a list from the cache; its cards are replaced by copies
     */
    private static void removeIcons(Map<String, Object> answer) {
        List<Map<String, Object>> cards = new ArrayList<>();
        for (Object card : (List<?>) answer.get("skills")) {
            Map<String, Object> copy = new LinkedHashMap<>();
            ((Map<?, ?>) card).forEach((name, value) -> copy.put(name.toString(), ICON.equals(name) ? "" : value));
            cards.add(copy);
        }
        answer.put("skills", cards);
        answer.put("items", cards);
    }

    private static Map<String, Object> body(Map<String, Object> params, int size) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(USER, HubValues.text(params, USER));
        body.put(REQUEST, HubValues.text(params, REQUEST));
        body.put("top_k", size);
        body.put(CATEGORY, HubValues.text(params, CATEGORY));
        String types = pluginTypes(HubValues.firstText(params, PLUGIN_TYPE, "skill_type"));
        if (!types.isEmpty()) {
            body.put(PLUGIN_TYPE, types);
        }
        if (params.get(TIMESTAMP) != null) {
            body.put(TIMESTAMP, params.get(TIMESTAMP));
        }
        return body;
    }

    private static String pluginTypes(String types) {
        return String.join(",", Arrays.stream(types.split(",")).map(HubRecommendations::pluginType)
                .filter(type -> !type.isEmpty()).distinct().toList());
    }

    /**
     * The hub knows {@code teamskills} as another name of {@code swarmskill}.
     *
     * @param type type of a skill in a request or in an answer of the hub
     * @return the type in lower case under the name the hub prefers
     */
    private static String pluginType(String type) {
        String normalized = type.strip().toLowerCase(Locale.ROOT);
        return "teamskills".equals(normalized) ? "swarmskill" : normalized;
    }

    private static Map<String, Object> load(HubApi market, Map<String, Object> body, Map<String, String> credentials,
            int size) {
        Map<String, Object> data = market.recommend(body, credentials);
        List<Map<String, Object>> cards = new ArrayList<>();
        if (data.get("items") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> card && cards.size() < size) {
                    addCard(cards, HubValues.object(card));
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put(REQUEST, orElse(HubValues.text(data, REQUEST), HubValues.text(body, REQUEST)));
        result.put(USER, HubValues.text(data, USER));
        result.put("source", HubValues.text(data, "source"));
        result.put(CATEGORY, orElse(HubValues.text(data, CATEGORY), HubValues.text(body, CATEGORY)));
        result.put(PLUGIN_TYPE, body.getOrDefault(PLUGIN_TYPE, ""));
        result.put("count", cards.size());
        result.put("skills", cards);
        result.put("items", cards);
        return result;
    }

    private static String orElse(String text, String otherwise) {
        return text.isEmpty() ? otherwise : text;
    }

    private static void addCard(List<Map<String, Object>> cards, Map<String, Object> item) {
        String assetId = HubValues.text(item, "asset_id");
        if (assetId.isEmpty()) {
            return;
        }
        String name = HubValues.firstText(item, "name", "asset_id");
        String summary = HubValues.text(item, "short_desc");
        String version = HubValues.text(item, "latest_version");
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("asset_id", assetId);
        card.put("name", name);
        card.put("display_name", HubValues.firstText(item, "display_name", "name", "asset_id"));
        card.put("summary", summary);
        card.put("short_desc", summary);
        card.put("version", version);
        card.put("latest_version", version);
        card.put("updated_at", HubValues.count(item, "update_time"));
        card.put(PLUGIN_TYPE, pluginType(HubValues.text(item, PLUGIN_TYPE)));
        card.put("skill_type", HubValues.skillType(item));
        card.put("tags", tags(item.get("tags")));
        card.put("score", HubValues.decimal(item.get("score")).orElse(0));
        String publisher = HubValues.text(item, "publisher_name");
        card.put("publisher_name", publisher);
        card.put("author", publisher);
        for (String counter : List.of("install_count", "like_count", "view_count")) {
            card.put(counter, HubValues.count(item, counter));
        }
        card.put(ICON, HubValues.text(item, ICON));
        card.put(CATEGORY, HubValues.text(item, CATEGORY));
        card.put("category_name", HubValues.text(item, "category_name"));
        cards.add(card);
    }

    private static List<String> tags(Object tags) {
        List<?> values = tags instanceof List<?> list ? list
                : List.of(tags == null ? new String[0] : tags.toString().split(","));
        return values.stream().filter(tag -> tag != null).map(tag -> tag.toString().strip())
                .filter(tag -> !tag.isEmpty()).toList();
    }
}
