/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.server.skill.FileTrees;
import com.openjiuwen.service.server.skill.SkillMessages;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * The market SkillNet: a search service whose results are directories of GitHub repositories.
 *
 * @since 2026-12-28
 */
final class SkillNetMarket implements AutoCloseable {
    /** Name of the market in requests, answers and records. */
    static final String SOURCE = "skillnet";

    private static final Logger log = LoggerFactory.getLogger(SkillNetMarket.class);
    private static final String KEY_PREFIX = "skills.skillNet.errors.";
    private static final int MAX_FINISHED_JOBS = 200;

    // The service has no HTTPS address. Nothing secret is sent, and what is installed comes from GitHub over HTTPS.
    private static final String SEARCH_HOST = "api-skillnet.openkg.cn";
    private static final ArtifactDownloads.Policy SEARCH = new ArtifactDownloads.Policy(List.of(SEARCH_HOST),
            8L * 1024 * 1024, Duration.ofSeconds(15), true, true);

    private final OnlineTransport transport;
    private final SkillNetRepository repository;
    private final SkillNetJobs jobs = new SkillNetJobs(MAX_FINISHED_JOBS);

    /**
     * Creates the market.
     *
     * @param transport sends the requests
     * @param environment environment lookup
     */
    SkillNetMarket(OnlineTransport transport, Function<String, String> environment) {
        this.transport = transport;
        this.repository = new SkillNetRepository(transport, environment, Duration.ofSeconds(1));
    }

    /**
     * Searches skills by text or by meaning.
     *
     * @param params {@code q} and the optional filters of the service
     * @return the skills found or the reason of the failure
     */
    Map<String, Object> search(Map<String, Object> params) {
        String query = OnlineParams.text(params, "q");
        if (query.isEmpty()) {
            return OnlineParams.refusal("缺少参数: q", null);
        }
        Map<String, Object> numbers = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> number : List.of(Map.entry("limit", 20), Map.entry("page", 1),
                Map.entry("min_stars", 0))) {
            Object value = params.get(number.getKey());
            OptionalLong parsed = value == null ? OptionalLong.of(number.getValue()) : OnlineParams.integer(value);
            if (parsed.isEmpty()) {
                return OnlineParams.refusal("参数 " + number.getKey() + " 必须是整数", null);
            }
            numbers.put(number.getKey(), parsed.getAsLong());
        }
        Object threshold = params.get("threshold");
        OptionalDouble similarity = threshold == null ? OptionalDouble.of(0.8) : OnlineParams.decimal(threshold);
        if (similarity.isEmpty()) {
            return OnlineParams.refusal("参数 threshold 必须是数字", null);
        }
        boolean isByMeaning = "vector".equals(params.get("mode"));
        String category = OnlineParams.text(params, "category");
        String order = OnlineParams.text(params, "sort_by");
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("q", query);
        parameters.put("mode", isByMeaning ? "vector" : "keyword");
        parameters.put("category", category.isEmpty() ? null : category);
        parameters.put("limit", numbers.get("limit"));
        parameters.put("page", isByMeaning ? null : numbers.get("page"));
        parameters.put("min_stars", isByMeaning ? null : numbers.get("min_stars"));
        parameters.put("sort_by", isByMeaning ? null : order.isEmpty() ? "stars" : order);
        parameters.put("threshold", isByMeaning ? Double.valueOf(similarity.getAsDouble()) : null);
        return request(query, parameters);
    }

    private Map<String, Object> request(String query, Map<String, Object> parameters) {
        Object answer;
        try {
            answer = transport.json("http://" + SEARCH_HOST + "/v1/search?" + OnlineParams.query(parameters),
                    Map.of(), SEARCH);
        } catch (HubFailure error) {
            log.warn("SkillNet search failed, code={} status={}", error.code(), error.status());
            return searchFailed();
        }
        if (!(answer instanceof Map<?, ?> document) || !(document.get("data") instanceof List<?> found)) {
            log.warn("SkillNet search failed, the answer has no results");
            return searchFailed();
        }
        List<Map<String, Object>> skills = new ArrayList<>();
        if (Boolean.TRUE.equals(document.get("success"))) {
            found.forEach(element -> {
                if (element instanceof Map<?, ?> item) {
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
        for (String key : List.of("skill_name", "skill_description", "author", "stars", "skill_url", "category")) {
            skill.put(key, item.get(key));
        }
        skill.putIfAbsent("stars", 0);
        return skill;
    }

    private static Map<String, Object> searchFailed() {
        return OnlineParams.refusal("搜索失败，请稍后重试。", KEY_PREFIX + "searchFailedFallback");
    }

    /**
     * Starts an installation and returns at once; the caller asks for its state with {@link #status}.
     *
     * @param params {@code url} and optionally {@code force}
     * @param store skills of the user
     * @param owner skills directory of the user
     * @param isTenant whether the user is a tenant and not the operator of this server
     * @return the id of the installation or the reason of the refusal
     */
    Map<String, Object> install(Map<String, Object> params, SkillStore store, Path owner, boolean isTenant) {
        String url = OnlineParams.text(params, "url");
        if (url.isEmpty()) {
            return OnlineParams.refusal("缺少参数: url", null);
        }
        String mirror = OnlineParams.text(params, "mirror_url");
        if (!mirror.isEmpty()) {
            // Python fetches the skill from any address the client names. Only the operator may choose a mirror here.
            return OnlineParams.refusal(mirror.matches("(?i)https?://[^/?#\\s]+\\S*")
                    ? "不支持由请求指定 mirror_url，请由管理员配置 GITHUB_MIRROR"
                    : "mirror_url 不是有效的 http(s) 地址", KEY_PREFIX + "invalidMirrorUrl");
        }
        boolean isForced = OnlineParams.isTrue(params.get("force"));
        // The token of the operator would open private repositories to every tenant.
        SkillNetRepository source = isTenant ? repository.withoutToken() : repository;
        String id = jobs.submit(owner, () -> run(source, url, store, isForced)).orElse(null);
        if (id == null) {
            return OnlineParams.refusal("安装任务过多，请稍后重试。", null);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("pending", true);
        result.put("install_id", id);
        return result;
    }

    /**
     * Returns the state of an installation.
     *
     * @param params {@code install_id}
     * @param owner skills directory of the user
     * @return the state
     */
    Map<String, Object> status(Map<String, Object> params, Path owner) {
        String id = OnlineParams.text(params, "install_id");
        if (id.isEmpty()) {
            return OnlineParams.refusal("缺少参数: install_id", null);
        }
        return jobs.status(owner, id).orElseGet(() -> OnlineParams.refusal("安装会话已过期，请重新点击安装。",
                KEY_PREFIX + "sessionExpired"));
    }

    private Map<String, Object> run(SkillNetRepository source, String url, SkillStore store,
            boolean isForced) {
        try {
            Path work = Files.createTempDirectory("jiuwenswarm_skillnet_");
            try {
                OnlinePackage content = OnlinePackage.open(source.download(url, work), work);
                String name = content.install(store, new OnlinePackage.Origin(SOURCE, url, null), null,
                        isForced);
                log.info("SkillNet skill installed, skill={}", name);
                Map<String, Object> skill = new LinkedHashMap<>();
                skill.put("name", name);
                skill.put("source", SOURCE);
                Map<String, Object> answer = new LinkedHashMap<>();
                answer.put("success", true);
                answer.put("status", "done");
                answer.put("skill", skill);
                return answer;
            } finally {
                FileTrees.delete(work);
            }
        } catch (SkillNetFailure error) {
            Map<String, Object> answer = error.answer();
            log.warn("SkillNet installation failed, reason={}", answer.getOrDefault("detail_key", "limit"));
            return answer;
        } catch (SkillPackageException error) {
            return refused(error);
        } catch (IOException error) {
            log.warn("SkillNet installation failed, a temporary file cannot be written", error);
            return new SkillNetFailure("installFailedFallback", "安装失败，请重试。", null).answer();
        }
    }

    private static Map<String, Object> refused(SkillPackageException error) {
        if (OnlinePackage.isWithoutSkill(error)) {
            return new SkillNetFailure("skillMdNotFound", "下载未完成或内容不完整，未找到 SKILL.md，请重试。", null).answer();
        }
        if (OnlinePackage.CODE_INSTALLED.equals(error.code())) {
            return new SkillNetFailure("skillAlreadyInstalled", "该技能已安装。", null).answer();
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("success", false);
        answer.put("status", "failed");
        answer.put("detail", SkillMessages.of(error));
        if (error.detailKey() != null) {
            answer.put("detail_key", error.detailKey());
            answer.put("detail_params", error.detailParams());
        }
        answer.put("code", error.code());
        return answer;
    }

    @Override
    public void close() {
        jobs.close();
    }
}
