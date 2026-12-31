/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.server.skill.FileTrees;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

/**
 * The page of one skill in the market.
 *
 * @since 2026-12-28
 */
final class HubDetails {
    private static final Logger log = LoggerFactory.getLogger(HubDetails.class);
    private static final String KEY_FAILED = "skills.swarmskillshub.errors.detailFailed";
    private static final String KEY_NOT_FOUND = "skills.swarmskillshub.errors.detailNotFound";
    private static final String CODE_FAILED = "SKILLHUB_DETAIL_FAILED";
    private static final String CODE_NOT_FOUND = "SKILLHUB_DETAIL_NOT_FOUND";
    private static final String ASSET_ID = "asset_id";
    private static final String VERSION = "version";
    private static final String DESCRIPTION = "detail_desc";

    private final HubApi hub;

    /**
     * Creates the details.
     *
     * @param hub the configured hub; a request cannot choose another one
     */
    HubDetails(HubApi hub) {
        this.hub = hub;
    }

    /**
     * Answers {@code skills.swarmskillshub.detail}.
     *
     * @param params parameters of the request
     * @return the payload
     */
    Map<String, Object> answer(Map<String, Object> params) {
        String assetId = HubValues.text(params, ASSET_ID);
        if (assetId.isEmpty() || ".".equals(assetId) || "..".equals(assetId) || assetId.contains("/")
                || assetId.contains("\\")) {
            return failed("asset_id 无效");
        }
        try {
            return describe(assetId);
        } catch (HubFailure failure) {
            log.warn("A hub skill cannot be described, code={} status={}", failure.code(), failure.status());
            return failed("SkillHub 详情请求失败");
        }
    }

    private Map<String, Object> describe(String assetId) {
        if (!(hub.get("/api/v1/plugins", Map.of(ASSET_ID, assetId, "page", 1, "page_size", 1)).get("items")
                instanceof List<?> items)) {
            return failed("SkillHub 资产列表响应格式错误");
        }
        Map<String, Object> asset = items.stream().filter(Map.class::isInstance)
                .map(item -> HubValues.object((Map<?, ?>) item))
                .filter(item -> assetId.equals(HubValues.text(item, ASSET_ID))).findFirst().orElse(Map.of());
        if (asset.isEmpty()) {
            return notFound("SkillHub 资产不存在");
        }
        // Many assets have no public_latest_version; the site of the hub then shows latest_version, too.
        String version = HubValues.firstText(asset, "public_latest_version", "latest_version");
        if (version.isEmpty()) {
            return notFound("SkillHub 资产无公开版本");
        }
        Map<String, Object> details;
        try {
            details = hub.get("/api/v1/plugins/" + HubValues.segment(assetId) + "/versions/"
                    + HubValues.segment(version), Map.of());
        } catch (HubFailure failure) {
            if (HubFailure.NOT_FOUND.equals(failure.code())) {
                log.debug("A version of a hub skill does not exist", failure);
                return notFound("SkillHub 资源不存在");
            }
            throw failure;
        }
        if (!assetId.equals(HubValues.text(details, ASSET_ID)) || !version.equals(HubValues.text(details, VERSION))) {
            return failed("SkillHub 版本详情与解析结果不一致");
        }
        Map<String, Object> data = merge(asset, details);
        if (HubValues.text(data, DESCRIPTION).isEmpty()) {
            data.put(DESCRIPTION, descriptionFromPackage(assetId, version));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put(ASSET_ID, assetId);
        result.put(VERSION, version);
        result.put("data", data);
        return result;
    }

    /**
     * Names every field that may leave the server; the hub adds internal ones.
     *
     * @param asset entry of the asset list, which has the ratings and the counters of the users
     * @param details description of the chosen version
     * @return the fields the page of the skill shows
     */
    private static Map<String, Object> merge(Map<String, Object> asset, Map<String, Object> details) {
        Map<String, Object> data = new LinkedHashMap<>();
        copyRequired(details, data, ASSET_ID, VERSION);
        copyOptional(details, data, "asset_type", "plugin_type");
        copyRequired(details, data, "name", "display_name", "short_desc", DESCRIPTION);
        copyOptional(details, data, "icon_uri", "publisher_id", "publisher_name");
        data.put("tags", details.get("tags") instanceof List<?> tags ? tags.stream().map(String::valueOf).toList()
                : List.of());
        copyOptional(details, data, "category_id", "category_name", "certification", "changelog");
        copyCounts(details, data, "install_count", "view_count");
        copyCounts(asset, data, "like_count", "star_count", "review_count");
        OptionalDouble rating = HubValues.decimal(asset.get("average_rating"));
        data.put("average_rating", rating.isPresent() ? rating.getAsDouble() : null);
        data.put("create_time", asset.get("create_time"));
        data.put("update_time", details.get("update_time"));
        data.put("review_summary", details.get("review_summary") instanceof Map<?, ?> summary ? summary : null);
        data.put("review_sections", details.get("review_sections") instanceof List<?> sections ? sections : List.of());
        return data;
    }

    private static void copyRequired(Map<String, Object> from, Map<String, Object> to, String... names) {
        for (String name : names) {
            to.put(name, from.get(name) == null ? "" : from.get(name).toString());
        }
    }

    private static void copyOptional(Map<String, Object> from, Map<String, Object> to, String... names) {
        for (String name : names) {
            to.put(name, from.get(name) == null ? null : from.get(name).toString());
        }
    }

    private static void copyCounts(Map<String, Object> from, Map<String, Object> to, String... names) {
        for (String name : names) {
            to.put(name, HubValues.count(from, name));
        }
    }

    /**
     * The page is useful without this text, so a failure leaves it empty.
     *
     * @param assetId the asset
     * @param version version whose package is read
     * @return the description, empty when the package has none or cannot be read
     */
    private String descriptionFromPackage(String assetId, String version) {
        try {
            Map<String, Object> artifact = hub.get("/api/v1/artifacts/" + HubValues.segment(assetId),
                    Map.of(VERSION, version));
            String address = HubValues.text(artifact, "download_url");
            if (address.isEmpty()) {
                return "";
            }
            Path directory = Files.createTempDirectory("hub-detail-");
            try {
                Path archive = hub.download(address, HubValues.text(artifact, "checksum_sha256"), directory);
                return HubPackage.description(archive, Files.createDirectory(directory.resolve("text")));
            } finally {
                FileTrees.delete(directory);
            }
        } catch (HubFailure failure) {
            log.warn("The package of a hub skill has no readable description, code={} status={}", failure.code(),
                    failure.status());
        } catch (IOException error) {
            log.warn("The package of a hub skill cannot be read", error);
        }
        return "";
    }

    private static Map<String, Object> failed(String detail) {
        return HubValues.failure(detail, KEY_FAILED, CODE_FAILED);
    }

    private static Map<String, Object> notFound(String detail) {
        return HubValues.failure(detail, KEY_NOT_FOUND, CODE_NOT_FOUND);
    }
}
