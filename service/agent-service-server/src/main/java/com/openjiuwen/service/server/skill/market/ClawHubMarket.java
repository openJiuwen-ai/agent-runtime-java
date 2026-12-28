/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.server.skill.FileTrees;
import com.openjiuwen.service.server.skill.SkillMessages;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * The market ClawHub (<a href="https://clawhub.ai">clawhub.ai</a>): search and installation with the token of the user.
 *
 * @since 2026-12-28
 */
final class ClawHubMarket {
    /** Name of the market in requests, answers and records. */
    static final String SOURCE = "clawhub";

    /** Translation key of a call without a token. */
    static final String TOKEN_MISSING = "skills.clawhub.errors.tokenNotConfigured";

    private static final Logger log = LoggerFactory.getLogger(ClawHubMarket.class);
    private static final String KEY_PREFIX = "skills.clawhub.errors.";
    private static final String BASE_URL = "https://clawhub.ai/api/v1/";
    private static final List<String> HOSTS = List.of("clawhub.ai");
    private static final ArtifactDownloads.Policy SEARCH = new ArtifactDownloads.Policy(HOSTS, 8L * 1024 * 1024,
            Duration.ofSeconds(30), false, true);
    private static final ArtifactDownloads.Policy DOWNLOAD = new ArtifactDownloads.Policy(HOSTS, 50L * 1024 * 1024,
            Duration.ofSeconds(120), false, true);

    private final OnlineTransport transport;

    /**
     * Creates the market.
     *
     * @param transport sends the requests
     */
    ClawHubMarket(OnlineTransport transport) {
        this.transport = transport;
    }

    /**
     * Searches skills by text.
     *
     * @param params {@code q} and optionally {@code limit}
     * @param token token of the user, may be empty
     * @return the skills found or the reason of the failure
     */
    Map<String, Object> search(Map<String, Object> params, String token) {
        String query = OnlineParams.text(params, "q");
        if (query.isEmpty()) {
            return OnlineParams.refusal("缺少参数: q", null);
        }
        if (token.isEmpty()) {
            return tokenMissing();
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("q", query);
        if (params.get("limit") != null) {
            OptionalLong limit = OnlineParams.integer(params.get("limit"));
            if (limit.isEmpty()) {
                return OnlineParams.refusal("参数 limit 必须是整数", null);
            }
            parameters.put("limit", limit.getAsLong());
        }
        if (!isSendable(token)) {
            return unsendable("searchFailed");
        }
        Object answer;
        try {
            answer = transport.json(BASE_URL + "search?" + OnlineParams.query(parameters), authorization(token),
                    SEARCH);
        } catch (HubFailure error) {
            return failure(error, "searchFailed");
        }
        List<Map<String, Object>> skills = new ArrayList<>();
        if (answer instanceof Map<?, ?> document && document.get("results") instanceof List<?> results) {
            results.forEach(result -> {
                if (result instanceof Map<?, ?> item) {
                    skills.add(skill(item));
                }
            });
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("query", query);
        result.put("count", skills.size());
        result.put("skills", skills);
        return result;
    }

    private static Map<String, Object> skill(Map<?, ?> item) {
        Map<String, Object> skill = new LinkedHashMap<>();
        copy(item, "slug", skill, "slug", "");
        copy(item, "displayName", skill, "display_name", "");
        copy(item, "summary", skill, "summary", "");
        copy(item, "version", skill, "version", "");
        copy(item, "updatedAt", skill, "updated_at", 0);
        copy(item, "ownerHandle", skill, "owner_handle", "");
        return skill;
    }

    private static void copy(Map<?, ?> from, String key, Map<String, Object> to, String newKey, Object fallback) {
        to.put(newKey, from.containsKey(key) ? from.get(key) : fallback);
    }

    /**
     * Downloads and installs one skill. Its directory is named after the slug, because several skills of the market
     * declare the same name.
     *
     * @param params {@code slug} and optionally {@code owner_handle}, {@code display_name}, {@code version},
     *     {@code tag} and {@code force}
     * @param token token of the user, may be empty
     * @param store skills of the user
     * @param skillsDirectory directory of the managed skills
     * @return the installed skill or the reason of the failure
     * @throws IOException when a temporary file cannot be written
     */
    Map<String, Object> install(Map<String, Object> params, String token, SkillStore store, Path skillsDirectory)
            throws IOException {
        String slug = OnlineParams.text(params, "slug");
        if (slug.isEmpty()) {
            return OnlineParams.refusal("缺少参数: slug", null);
        }
        if (!isDirectoryName(slug)) {
            return OnlineParams.refusal("invalid skill name: " + slug, null);
        }
        boolean isForced = OnlineParams.isTrue(params.get("force"));
        boolean isInstalled = Files.exists(skillsDirectory.resolve(slug), LinkOption.NOFOLLOW_LINKS);
        if (Files.exists(store.searchDirectories().get(0).resolve(slug))) {
            return failure(new SkillPackageException("SKILL_IS_BUILTIN", "技能 " + slug + " 是内置总目录，不可覆盖",
                    "skills.errors.builtinCapability", Map.of("name", slug)), isForced);
        }
        if (token.isEmpty()) {
            return tokenMissing();
        }
        if (isInstalled && !isForced) {
            return alreadyInstalled(slug, false);
        }
        if (!isSendable(token)) {
            return unsendable("downloadFailed");
        }
        Path work = Files.createTempDirectory("jiuwenswarm_clawhub_");
        try {
            Path archive = transport.file(BASE_URL + "download?" + OnlineParams.query(downloadParameters(params, slug)),
                    authorization(token), DOWNLOAD, work);
            OnlinePackage content = OnlinePackage.open(archive, work);
            String owner = OnlineParams.text(params, "owner_handle");
            String shownName = OnlineParams.text(params, "display_name");
            String displayName = shownName.isEmpty() ? content.name() : shownName;
            String address = SOURCE + ":" + (owner.isEmpty() ? "" : owner + "/") + slug;
            String name = content.install(store, new OnlinePackage.Origin(SOURCE, address, displayName), slug,
                    isForced);
            log.info("ClawHub skill installed, skill={}", name);
            Map<String, Object> skill = new LinkedHashMap<>();
            skill.put("name", name);
            skill.put("display_name", displayName);
            skill.put("source", SOURCE);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("skill", skill);
            return result;
        } catch (HubFailure error) {
            return failure(error, "downloadFailed");
        } catch (SkillPackageException error) {
            return failure(error, isForced);
        } finally {
            FileTrees.delete(work);
        }
    }

    private static Map<String, Object> downloadParameters(Map<String, Object> params, String slug) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("slug", slug);
        Map.of("owner_handle", "ownerHandle", "version", "version", "tag", "tag").forEach((key, name) -> {
            String value = OnlineParams.text(params, key);
            if (!value.isEmpty()) {
                parameters.put(name, value);
            }
        });
        return parameters;
    }

    /**
     * The ledger and its lock lie next to the skills, so a skill of that name would take their place.
     *
     * @param slug name of the skill in the market
     * @return true when a skill directory may have this name
     */
    private static boolean isDirectoryName(String slug) {
        try {
            SkillPackages.validateName(slug);
        } catch (SkillPackageException ignored) {
            // The answer names the slug; the reason in the exception is for package authors.
            return false;
        }
        return !slug.equalsIgnoreCase(ClawHubToken.LEDGER) && !slug.equalsIgnoreCase(ClawHubToken.LEDGER + ".lock");
    }

    private static Map<String, String> authorization(String token) {
        return Map.of("Authorization", "Bearer " + token);
    }

    /**
     * A header holds visible ASCII only. The HTTP client would quote the token in its complaint.
     *
     * @param token token of the user
     * @return true when every character can stand in a request header
     */
    private static boolean isSendable(String token) {
        return token.chars().allMatch(character -> character > ' ' && character < 0x7F);
    }

    private static Map<String, Object> unsendable(String key) {
        return OnlineParams.refusal("ClawHub CLI token 含有不支持的字符，请重新配置", KEY_PREFIX + key);
    }

    private static Map<String, Object> tokenMissing() {
        return OnlineParams.refusal("未配置 ClawHub CLI token，请先配置", TOKEN_MISSING);
    }

    private static Map<String, Object> failure(HubFailure error, String key) {
        log.warn("ClawHub request failed, code={} status={}", error.code(), error.status());
        boolean isRefused = HubFailure.REJECTED.equals(error.code()) || HubFailure.NOT_FOUND.equals(error.code());
        return isRefused && error.status() > 0
                ? OnlineParams.refusal("HTTP " + error.status(), KEY_PREFIX + "httpError")
                : OnlineParams.refusal(error.getMessage(), KEY_PREFIX + key);
    }

    private static Map<String, Object> failure(SkillPackageException error, boolean isForced) {
        if (OnlinePackage.isWithoutSkill(error)) {
            return OnlineParams.refusal("下载内容不完整，未找到 SKILL.md", KEY_PREFIX + "skillMdNotFound");
        }
        if (OnlinePackage.CODE_INSTALLED.equals(error.code())) {
            return alreadyInstalled(String.valueOf(error.detailParams().get("name")), isForced);
        }
        Map<String, Object> answer = OnlineParams.refusal(SkillMessages.of(error), error.detailKey());
        answer.put("code", error.code());
        if (!error.detailParams().isEmpty()) {
            answer.put("detail_params", error.detailParams());
        }
        return answer;
    }

    /**
     * The WebUI offers to replace the skill when it sees the key. That cannot help when the permission was given and
     * another skill declares the same name.
     *
     * @param name directory name of the installed skill
     * @param isForced whether the user has already allowed to replace the skill
     * @return the refusal, with a translation key only when the permission is still missing
     */
    private static Map<String, Object> alreadyInstalled(String name, boolean isForced) {
        return OnlineParams.refusal("技能 " + name + " 已安装", isForced ? null : KEY_PREFIX + "skillAlreadyInstalled");
    }
}
