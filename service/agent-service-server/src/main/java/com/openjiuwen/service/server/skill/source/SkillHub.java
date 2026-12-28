/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Speaks the protocol of SwarmSkills Hub with one configured source.
 *
 * <p>Source: {@code jiuwenswarm/extensions/swarm_skill_hub/provider.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @since 2026-12-28
 */
final class SkillHub {
    private static final long MAX_ANSWER_BYTES = 16L * 1024 * 1024;
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(60);
    private static final String ASSET_ID = "asset_id";

    /** Filters of a search and the parameters of the hub they are sent as. */
    private static final Map<String, String> FILTERS = Map.of("skill_type", "plugin_type", "author", "publisher_name",
            ASSET_ID, ASSET_ID, "asset_type", "asset_type", "publisher_id", "publisher_id");

    private static final String CODE_DESCRIPTOR_INVALID = "artifact_descriptor_invalid";
    private static final String CODE_DOWNLOAD_FAILED = "artifact_download_failed";

    private final SkillSource source;
    private final ArtifactDownloads downloads;
    private final Function<String, String> environment;

    /**
     * Creates the access to one source.
     *
     * @param source the source
     * @param downloads sends the requests
     * @param environment environment lookup, for the key of signatures
     */
    SkillHub(SkillSource source, ArtifactDownloads downloads, Function<String, String> environment) {
        this.source = source;
        this.downloads = downloads;
        this.environment = environment;
    }

    /**
     * Searches the catalogue.
     *
     * @param text what to look for, empty for everything
     * @param page number of the page, from 1
     * @param pageSize entries of one page
     * @param filters filters of the request; unknown ones are ignored
     * @return the page
     * @throws SourceFailure when the hub does not answer as promised
     */
    Page search(String text, int page, int pageSize, Map<?, ?> filters) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("page", String.valueOf(page));
        query.put("page_size", String.valueOf(pageSize));
        String order = HubValues.text(filters.get("order_by"));
        query.put("order_by", order.isEmpty() ? "install_count" : order);
        query.put("desc", String.valueOf(HubValues.flag(filters.get("desc"), true)));
        query.put("search_keyword", text);
        FILTERS.forEach((filter, parameter) -> query.put(parameter, HubValues.text(filters.get(filter))));
        Map<String, Object> data = get("/api/v1/plugins", query);
        if (!(data.get("items") instanceof List<?> items)) {
            throw new SourceFailure(null, "SwarmSkillHub items 格式错误");
        }
        List<SkillCandidate> candidates = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> raw)) {
                throw new SourceFailure(null, "SwarmSkillHub item 格式错误");
            }
            candidates.add(SkillCandidate.of(raw));
        }
        Long total = null;
        Object given = HubValues.either(data, "total", "total_count");
        if (given instanceof Number || given instanceof String count && count.matches("\\s*\\d{1,18}\\s*")) {
            total = HubValues.integer(given);
        }
        return new Page(candidates, total, total != null && (long) page * pageSize < total ? page + 1 : null);
    }

    /**
     * Finds one skill in the catalogue.
     *
     * @param skillId identifier of the skill
     * @return the skill, empty when the hub does not offer it any more
     * @throws SourceFailure when the hub does not answer as promised
     */
    Optional<SkillCandidate> find(String skillId) {
        return search("", 1, 2, Map.of(ASSET_ID, skillId)).items().stream()
                .filter(candidate -> candidate.skillId().equals(skillId)).findFirst();
    }

    /**
     * Downloads and checks the package of one version.
     *
     * @param skillId identifier of the skill
     * @param versionId identifier of the version
     * @param directory existing directory that receives the file
     * @return the package
     * @throws SourceFailure when it cannot be downloaded or is not genuine
     */
    Download download(String skillId, String versionId, Path directory) {
        SkillArtifact artifact = SkillArtifact.of(skillId, versionId,
                get("/api/v1/artifacts/" + encode(skillId).replace("+", "%20"), Map.of("version", versionId)));
        requireAllowed(artifact.downloadUrl());
        HubSignature.requireChecksum(artifact);
        Path file;
        try {
            file = downloads.download(artifact.downloadUrl(), Map.of(), artifact.sha256(), source.downloads(),
                    directory);
        } catch (HubFailure failure) {
            throw downloadFailed(failure);
        }
        if (artifact.contentLength().isPresent() && artifact.contentLength().getAsLong() != sizeOf(file)) {
            throw new SourceFailure(CODE_DOWNLOAD_FAILED, "artifact content length does not match");
        }
        return new Download(artifact, file, HubSignature.verify(artifact, environment).orElse(null));
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException error) {
            throw new SourceFailure(CODE_DOWNLOAD_FAILED, "the downloaded file cannot be read", error);
        }
    }

    /**
     * The downloader checks the host as well, but the user has to be told which host to allow.
     *
     * @param url the download address the hub gave
     */
    private void requireAllowed(String url) {
        String scheme = url.substring(0, Math.max(url.indexOf(':'), 0)).toLowerCase(Locale.ROOT);
        String host = SkillSource.hostOf(url);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new SourceFailure(null, "skill 下载 URL 必须使用 HTTP 或 HTTPS");
        }
        if (host.isEmpty()) {
            throw new SourceFailure(null, "skill 下载 URL 缺少主机名");
        }
        if (URI.create(url).getUserInfo() != null) {
            throw new SourceFailure(null, "skill 下载 URL 不能包含用户信息");
        }
        if (source.downloads().allowedHosts().stream().noneMatch(rule -> isMatching(host, rule))) {
            throw new SourceFailure(null, "skill 下载 URL 主机不在来源白名单: " + host
                    + "，请在来源 download_policy.allowed_hosts 中配置该主机");
        }
        if ("http".equals(scheme) && !source.downloads().isInsecureHttpAllowed()) {
            throw new SourceFailure(CODE_DESCRIPTOR_INVALID, "下载 URL 必须是 HTTPS 地址");
        }
    }

    private static boolean isMatching(String host, String rule) {
        String[] labels = host.split("\\.", -1);
        String[] pattern = rule.split("\\.", -1);
        boolean isMatching = labels.length == pattern.length;
        for (int index = 0; isMatching && index < labels.length; index++) {
            isMatching = "*".equals(pattern[index]) || labels[index].equals(pattern[index]);
        }
        return isMatching;
    }

    private static SourceFailure downloadFailed(HubFailure failure) {
        return switch (failure.code()) {
            case HubFailure.CHECKSUM_MISMATCH -> new SourceFailure("artifact_checksum_mismatch",
                    "下载文件校验失败（SHA256 不匹配）", failure);
            case HubFailure.TOO_LARGE -> new SourceFailure(CODE_DOWNLOAD_FAILED, "下载内容超过来源允许的最大大小", failure);
            default -> new SourceFailure(CODE_DOWNLOAD_FAILED, "下载网络失败: " + failure.getMessage(), failure);
        };
    }

    private Map<String, Object> get(String path, Map<String, String> query) {
        String host = SkillSource.hostOf(source.endpoint());
        String scheme = source.endpoint().replaceFirst(":.*", "").toLowerCase(Locale.ROOT);
        if (host.isEmpty() || !"http".equals(scheme) && !"https".equals(scheme)) {
            throw new SourceFailure(null, "无法连接 SwarmSkillHub: the address of the source is not usable");
        }
        String url = source.endpoint() + path + "?" + query.entrySet().stream()
                .filter(parameter -> !parameter.getValue().isEmpty())
                .map(parameter -> parameter.getKey() + "=" + encode(parameter.getValue()))
                .collect(Collectors.joining("&"));
        // The administrator chose the scheme of this address; allow_insecure_http is about downloads only.
        ArtifactDownloads.Policy policy = new ArtifactDownloads.Policy(List.of(host), MAX_ANSWER_BYTES, ANSWER_TIMEOUT,
                "http".equals(scheme), source.downloads().isTlsVerified());
        Object answer;
        try {
            answer = downloads.json(url, Map.of(), policy);
        } catch (HubFailure failure) {
            throw requestFailed(failure);
        }
        if (!(answer instanceof Map<?, ?> envelope)) {
            throw new SourceFailure(null, "SwarmSkillHub API 响应格式错误");
        }
        requireSuccess(envelope);
        if (!(envelope.get("data") instanceof Map<?, ?> data)) {
            throw new SourceFailure(null, "SwarmSkillHub API data 格式错误");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        data.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static void requireSuccess(Map<?, ?> envelope) {
        long code;
        try {
            code = envelope.containsKey("code") ? HubValues.integer(envelope.get("code")) : 200;
        } catch (NumberFormatException error) {
            throw new SourceFailure(null, "SwarmSkillHub API code 格式错误", error);
        }
        if (code != 200) {
            String message = HubValues.text(envelope.get("message"));
            throw new SourceFailure(null, message.isEmpty() ? "SwarmSkillHub API 返回失败" : message);
        }
    }

    private static SourceFailure requestFailed(HubFailure failure) {
        if (failure.status() >= 300) {
            return new SourceFailure(null,
                    failure.getMessage().replaceFirst("^.*?HTTP ", "SwarmSkillHub API 错误 HTTP "), failure);
        }
        return new SourceFailure(null, HubFailure.MALFORMED.equals(failure.code())
                ? "SwarmSkillHub API 响应不是合法 JSON" : "无法连接 SwarmSkillHub: " + failure.getMessage(), failure);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * One page of a search.
     *
     * @param items the candidates
     * @param total number of all candidates, null when the hub does not tell
     * @param nextPage number of the next page, null when there is none or the total is unknown
     */
    record Page(List<SkillCandidate> items, Long total, Integer nextPage) {
    }

    /**
     * A downloaded package.
     *
     * @param artifact what the hub tells about it
     * @param file the package
     * @param verification what the installation record keeps about its signature, null for an unsigned package
     */
    record Download(SkillArtifact artifact, Path file, Map<String, Object> verification) {
    }
}
