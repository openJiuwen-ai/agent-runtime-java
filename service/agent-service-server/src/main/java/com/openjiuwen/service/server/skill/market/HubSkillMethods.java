/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

/**
 * Answers the RPCs of the skill market of SwarmSkills Hub.
 *
 * <p>Except for some refusals of an installation, a failure is a successful answer whose payload says
 * {@code success: false}; the WebUI and the online search read it there.
 *
 * <p>Source of the behaviour: {@code jiuwenswarm/server/runtime/skill/skill_manager.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @since 2026-12-28
 */
public final class HubSkillMethods implements SkillMethods {
    private static final Logger log = LoggerFactory.getLogger(HubSkillMethods.class);
    private static final String INFO = "skills.teamskillshub.info";
    private static final String SEARCH = "skills.teamskillshub.search";
    private static final String INSTALL = "skills.teamskillshub.install";
    private static final String MARKET_URL = "market_url";
    private static final String RECOMMEND = "skills.swarmskillshub.recommend";
    private static final String DETAIL = "skills.swarmskillshub.detail";
    private static final Set<String> TRUE_TEXTS = Set.of("1", "true", "yes", "on");
    private static final int MAX_PAGE_SIZE = 100;
    private static final String ASSET_ID = "asset_id";
    private static final String PUBLISHER_ID = "publisher_id";
    private static final String VERSION = "version";

    private final HubApi hub;
    private final HubCatalogCache cache;
    private final HubRecommendations recommendations;
    private final HubDetails details;
    private final HubInstaller installer;

    /**
     * Creates the group.
     *
     * @param hub access to the hub
     * @param environment environment lookup, the same as that of {@code hub}
     */
    public HubSkillMethods(HubAccess hub, Function<String, String> environment) {
        this(new HubHttp(hub, new ArtifactDownloads(), environment), new HubCatalogCache());
    }

    /**
     * Creates the group from its parts.
     *
     * @param hub the configured hub
     * @param cache remembers the lists of the hub
     */
    HubSkillMethods(HubApi hub, HubCatalogCache cache) {
        this.hub = hub;
        this.cache = cache;
        this.recommendations = new HubRecommendations(hub, cache);
        this.details = new HubDetails(hub);
        this.installer = new HubInstaller(hub);
    }

    @Override
    public Set<String> methods() {
        return Set.of(INFO, SEARCH, INSTALL, RECOMMEND, DETAIL);
    }

    @Override
    public HandlerResult answer(E2ARequestContext request, SkillStore store) {
        Map<String, Object> params = paramsOf(request);
        return switch (request.method()) {
            case INFO -> HandlerResult.ok(info(params));
            case SEARCH -> HandlerResult.ok(search(params));
            case INSTALL -> installer.install(params, store);
            case RECOMMEND -> HandlerResult.ok(recommendations.answer(params));
            case DETAIL -> HandlerResult.ok(details.answer(params));
            default -> HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                    "Method is not implemented: " + request.method());
        };
    }

    /**
     * The WebUI never names another market, but the protocol allows it. A tenant could make the server call addresses
     * of its own choice that way, so there the parameter is left out.
     *
     * @param request the request
     * @return its parameters, without the address of a market when a tenant sent it
     */
    private static Map<String, Object> paramsOf(E2ARequestContext request) {
        if (request.tenantIdentity() == null || !request.params().containsKey(MARKET_URL)) {
            return request.params();
        }
        Map<String, Object> params = new LinkedHashMap<>(request.params());
        params.remove(MARKET_URL);
        return params;
    }

    private Map<String, Object> info(Map<String, Object> params) {
        String assetId = HubValues.text(params, ASSET_ID);
        String version = HubValues.text(params, VERSION);
        if (assetId.isEmpty() || version.isEmpty()) {
            return HubValues.failure("缺少参数: " + (assetId.isEmpty() ? ASSET_ID : VERSION), null, null);
        }
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("data", hub.at(HubValues.text(params, MARKET_URL)).get(
                    "/api/v1/artifacts/" + HubValues.segment(assetId), Map.of(VERSION, version)));
            result.put("success", true);
            result.put(ASSET_ID, assetId);
            result.put(VERSION, version);
            return result;
        } catch (HubFailure failure) {
            log.warn("Hub skill not found, code={} status={}", failure.code(), failure.status());
            return HubValues.failure(failure.getMessage(), null, null);
        }
    }

    private Map<String, Object> search(Map<String, Object> params) {
        OptionalLong pageSize = HubValues.integer(params.getOrDefault("page_size", params.getOrDefault("limit", 20)));
        OptionalLong page = HubValues.integer(params.getOrDefault("page", 1));
        if (pageSize.isEmpty() || page.isEmpty()) {
            return HubValues.failure("参数 " + (pageSize.isEmpty() ? "page_size" : "page") + " 必须是整数", null, null);
        }
        String text = HubValues.text(params, "q");
        String order = HubValues.text(params, "order_by");
        Object descending = params.getOrDefault("desc", true);
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("page", Math.max(1, page.getAsLong()));
        query.put("page_size", Math.max(1, Math.min(pageSize.getAsLong(), MAX_PAGE_SIZE)));
        query.put("order_by", order.isEmpty() ? "install_count" : order);
        query.put("desc", String.valueOf(TRUE_TEXTS.contains(
                String.valueOf(descending).strip().toLowerCase(Locale.ROOT))));
        putText(query, "search_keyword", text);
        putText(query, "plugin_type", HubValues.firstText(params, "skill_type", "plugin_type"));
        putText(query, "publisher_name", HubValues.text(params, "author"));
        putText(query, ASSET_ID, HubValues.text(params, "search_asset_id"));
        putText(query, "asset_type", HubValues.text(params, "search_asset_type"));
        putText(query, PUBLISHER_ID, HubValues.text(params, "search_publisher_id"));
        try {
            HubApi market = hub.at(HubValues.text(params, MARKET_URL));
            if ("prefer_cache".equals(params.get("cache_mode")) && !query.containsKey(PUBLISHER_ID)) {
                return cache.read(HubCatalogCache.key(List.of(market.baseUrl(), "search", query)), false,
                        Boolean.TRUE.equals(params.get("refresh")), () -> search(market, text, query))
                        .answer(found(text, List.of()));
            }
            return search(market, text, query);
        } catch (HubFailure failure) {
            log.warn("Hub search failed, code={} status={}", failure.code(), failure.status());
            return HubValues.failure(failure.getMessage(), "skills.teamskillshub.errors.searchFailed", null);
        }
    }

    private static void putText(Map<String, Object> query, String key, String value) {
        if (!value.isEmpty()) {
            query.put(key, value);
        }
    }

    private static Map<String, Object> search(HubApi market, String text, Map<String, Object> query) {
        List<Map<String, Object>> cards = new ArrayList<>();
        if (market.get("/api/v1/plugins", query).get("items") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> asset) {
                    addCard(cards, HubValues.object(asset));
                }
            }
        }
        return found(text, cards);
    }

    private static Map<String, Object> found(String text, List<Map<String, Object>> cards) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("query", text);
        result.put("count", cards.size());
        result.put("skills", cards);
        return result;
    }

    private static void addCard(List<Map<String, Object>> cards, Map<String, Object> item) {
        String type = HubValues.text(item, "plugin_type").toLowerCase(Locale.ROOT);
        boolean isTeamSkill = HubValues.isTeamType(type);
        if (!isTeamSkill && !HubValues.SINGLE_TYPES.contains(type)) {
            log.debug("A hub asset of another type was left out");
            return;
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put(ASSET_ID, HubValues.text(item, ASSET_ID));
        card.put("name", HubValues.firstText(item, "name", ASSET_ID));
        card.put("display_name", HubValues.firstText(item, "display_name", "name", ASSET_ID));
        card.put("summary", HubValues.text(item, "short_desc"));
        card.put(VERSION, HubValues.text(item, "latest_version"));
        card.put("author", HubValues.text(item, "publisher_name"));
        card.put("category", HubValues.text(item, "category_name"));
        card.put("native_score", item.get("install_count"));
        card.put("updated_at", HubValues.count(item, "update_time"));
        card.put("plugin_type", type);
        card.put("is_team_skill", isTeamSkill);
        card.put("skill_type", HubValues.skillType(item));
        cards.add(card);
    }
}
