/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.PrebuiltSkillDownload;
import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.SourceConfigs;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Answers the RPCs of the configured skill sources: search, installation and updates.
 *
 * <p>A failure is a successful RPC whose payload says {@code success: false}, because the WebUI reads the business code
 * and the text from there.
 *
 * @since 2026-12-28
 */
public final class SourceSkillMethods implements SkillMethods {
    private static final Logger log = LoggerFactory.getLogger(SourceSkillMethods.class);
    private static final Set<String> METHODS = Set.of("skills.source.providers",
            "skills.source.search",
            "skills.source.install",
            "skills.updates.check",
            "skills.update");

    /** Filters that would carry a credential or an identity to the hub. */
    private static final Set<String> PROTECTED_FILTERS = Set.of("token", "authorization", "password", "secret",
            "signature", "download_url", "user_id", "group_id", "bot_id", "service_id", "agent_id");

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_MESSAGE_LENGTH = 500;
    private static final String SUCCESS = "success";
    private static final String SOURCE_ID = "source_id";
    private static final String SKILL_ID = "skill_id";
    private static final String VERSION_ID = "version_id";
    private static final String TARGET_VERSION_ID = "target_version_id";
    private static final String EXPECTED_VERSION_ID = "expected_current_version_id";
    private static final String SOURCE_IDS = "source_ids";
    private static final String CODE_INVALID_PARAMS = "invalid_params";
    private static final String CODE_MISSING_PARAMS = "missing_params";

    private final SourceConfigs configs;
    private final ArtifactDownloads downloads;
    private final Function<String, String> environment;
    private final EnterpriseEdition edition;

    /**
     * Creates the group for an edition.
     *
     * @param configs the sources an administrator configured
     * @param downloads downloads packages
     * @param environment environment lookup, for the secrets the sources refer to
     * @param edition the edition the process runs; only the personal one has the public hub as default source
     */
    public SourceSkillMethods(SourceConfigs configs, ArtifactDownloads downloads,
            Function<String, String> environment, EnterpriseEdition edition) {
        this.configs = configs;
        this.downloads = downloads;
        this.environment = environment;
        this.edition = edition;
    }

    @Override
    public Set<String> methods() {
        return METHODS;
    }

    /**
     * Gives the installer of prebuilt skills access to the sources of an instance.
     *
     * @param rows rows of the slot {@code source_config} of the instance
     * @return downloads the packages of these sources
     */
    public PrebuiltSkillDownload prebuiltDownload(List<Map<String, Object>> rows) {
        return new SourcePrebuiltDownload(sourcesOf(rows), this::hub);
    }

    @Override
    public HandlerResult answer(E2ARequestContext request, SkillStore store) throws IOException {
        Map<String, Object> params = request.params();
        SkillSources sources = sourcesOf(configs.of(request));
        return HandlerResult.ok(switch (request.method()) {
            case "skills.source.providers" -> providers(sources);
            case "skills.source.search" -> search(params, sources);
            case "skills.source.install" -> install(params, sources, store);
            case "skills.updates.check" -> checkUpdates(params, sources, store);
            case "skills.update" -> update(params, sources, store);
            default -> throw new IllegalArgumentException("Not a method of skill sources: " + request.method());
        });
    }

    private SkillSources sourcesOf(List<Map<String, Object>> rows) {
        SkillSources sources = SkillSources.of(rows, environment);
        return edition.isEnterprise() ? sources : sources.withPublicHub();
    }

    private SkillHub hub(SkillSource source) {
        return new SkillHub(source, downloads, environment);
    }

    private static Map<String, Object> providers(SkillSources sources) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put("providers", sources.describe());
        return result;
    }

    private Map<String, Object> search(Map<String, Object> params, SkillSources sources) {
        String sourceId = HubValues.text(params.get(SOURCE_ID));
        if (sourceId.isEmpty()) {
            return failure(CODE_MISSING_PARAMS, "source_id is required");
        }
        long page;
        long pageSize;
        try {
            page = params.containsKey("page") ? HubValues.integer(params.get("page")) : 1;
            pageSize = params.containsKey("page_size") ? HubValues.integer(params.get("page_size")) : 20;
        } catch (NumberFormatException error) {
            return failure(CODE_INVALID_PARAMS, "page and page_size must be integers");
        }
        if (page < 1 || page > Integer.MAX_VALUE || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            return failure(CODE_INVALID_PARAMS, "page must be >= 1 and page_size must be 1..100");
        }
        Object given = params.get("filter") == null ? Map.of() : params.get("filter");
        if (!(given instanceof Map<?, ?> filters)) {
            return failure(CODE_INVALID_PARAMS, "filter must be an object");
        }
        if (filters.keySet().stream().map(key -> String.valueOf(key).strip().toLowerCase(Locale.ROOT))
                .anyMatch(PROTECTED_FILTERS::contains)) {
            return failure(CODE_INVALID_PARAMS, "filter contains a protected field");
        }
        try {
            SkillHub.Page found = hub(sources.require(sourceId, SkillSource.SEARCH))
                    .search(HubValues.text(params.get("q")), (int) page, (int) pageSize, filters);
            requireDistinct(found.items());
            List<Map<String, Object>> items = found.items().stream().map(item -> item.card(sourceId)).toList();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put(SUCCESS, true);
            result.put("source", sourceId);
            result.put(SOURCE_ID, sourceId);
            result.put("items", items);
            result.put("skills", items);
            result.put("total", found.total());
            result.put("page", page);
            result.put("page_size", pageSize);
            result.put("count", items.size());
            result.put("next_page", found.nextPage());
            return result;
        } catch (SourceFailure failure) {
            log.warn("Skill source search failed, source_id={} reason={}", sourceId, failure.getMessage());
            return failure(failure.codeOr("source_unavailable"), failure.getMessage());
        }
    }

    private static void requireDistinct(List<SkillCandidate> items) {
        long distinct = items.stream().map(item -> List.of(item.skillId(), item.versionId())).distinct().count();
        if (distinct != items.size()) {
            throw new SourceFailure("source_response_invalid", "provider returned a duplicate artifact");
        }
    }

    private Map<String, Object> install(Map<String, Object> params, SkillSources sources, SkillStore store)
            throws IOException {
        Optional<String> wrong = wrongText(params, SOURCE_ID, SKILL_ID, VERSION_ID);
        if (wrong.isPresent()) {
            return failure(CODE_INVALID_PARAMS, wrong.get() + " must be a string");
        }
        String sourceId = HubValues.text(params.get(SOURCE_ID));
        String skillId = HubValues.text(params.get(SKILL_ID));
        String versionId = HubValues.text(params.get(VERSION_ID));
        if (sourceId.isEmpty() || skillId.isEmpty() || versionId.isEmpty()) {
            return failure(CODE_MISSING_PARAMS, "source_id, skill_id and version_id are required");
        }
        Object force = params.containsKey("force") ? params.get("force") : Boolean.FALSE;
        if (!(force instanceof Boolean isForced)) {
            return failure(CODE_INVALID_PARAMS, "force must be a boolean");
        }
        return install(InstallRequest.of(sourceId, skillId, versionId, isForced, params), sources, store);
    }

    private Map<String, Object> install(InstallRequest request, SkillSources sources, SkillStore store)
            throws IOException {
        try {
            SkillHub hub = hub(sources.require(request.sourceId(), SkillSource.GET_ARTIFACT));
            return installed(SkillInstallations.summary(new SourceInstaller(hub, store).install(request), store));
        } catch (SourceFailure failure) {
            log.warn("Skill source install failed, source_id={} skill_id={} version_id={} reason={}",
                    request.sourceId(), request.skillId(), request.versionId(), failure.getMessage());
            return failure(failure.codeOr("source_install_failed"), failure.getMessage());
        }
    }

    private Map<String, Object> update(Map<String, Object> params, SkillSources sources, SkillStore store)
            throws IOException {
        Optional<String> wrong = wrongText(params, SOURCE_ID, SKILL_ID, TARGET_VERSION_ID, VERSION_ID,
                EXPECTED_VERSION_ID);
        if (wrong.isPresent()) {
            return failure(CODE_INVALID_PARAMS, wrong.get() + " must be a string");
        }
        String sourceId = HubValues.text(params.get(SOURCE_ID));
        String skillId = HubValues.text(params.get(SKILL_ID));
        String target = HubValues.firstText(params, TARGET_VERSION_ID, VERSION_ID);
        if (sourceId.isEmpty() || skillId.isEmpty() || target.isEmpty()) {
            return failure(CODE_MISSING_PARAMS, "source_id, skill_id and target_version_id are required");
        }
        Optional<Map<String, Object>> existing = SkillInstallations.find(store.installations(), sourceId, skillId);
        if (existing.isEmpty()) {
            return failure("skill_not_found", "installed SkillRef was not found");
        }
        String current = HubValues.text(existing.get().get(VERSION_ID));
        // Asked before the expected version is compared: a client that repeats a finished update expects the old one.
        if (target.equals(current)) {
            return installed(SkillInstallations.describe(existing.get(), store));
        }
        String expected = HubValues.text(params.get(EXPECTED_VERSION_ID));
        if (!expected.isEmpty() && !expected.equals(current)) {
            return failure("skill_version_conflict", "expected " + expected + ", current version is " + current);
        }
        return install(InstallRequest.of(sourceId, skillId, target, true, params).asUpdate(), sources, store);
    }

    private Map<String, Object> checkUpdates(Map<String, Object> params, SkillSources sources, SkillStore store) {
        if (params.get(SOURCE_IDS) != null && !(params.get(SOURCE_IDS) instanceof List)) {
            return failure(CODE_INVALID_PARAMS, "source_ids must be an array");
        }
        Set<String> requested = new LinkedHashSet<>();
        if (params.get(SOURCE_IDS) instanceof List<?> ids) {
            ids.forEach(id -> requested.add(HubValues.text(id)));
        }
        requested.add(HubValues.text(params.get(SOURCE_ID)));
        requested.remove("");
        Map<String, List<Map<String, Object>>> installed = new LinkedHashMap<>();
        for (Map<String, Object> record : store.installations()) {
            String sourceId = HubValues.text(record.get(SOURCE_ID));
            boolean isComplete = !sourceId.isEmpty() && !HubValues.text(record.get(SKILL_ID)).isEmpty()
                    && !HubValues.text(record.get(VERSION_ID)).isEmpty();
            if (isComplete && (requested.isEmpty() || requested.contains(sourceId))) {
                installed.computeIfAbsent(sourceId, ignored -> new ArrayList<>()).add(record);
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        installed.forEach((sourceId, records) -> items.addAll(updatesOf(sourceId, records, sources)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put("items", items);
        result.put("count", items.size());
        return result;
    }

    /**
     * One hub that fails must not hide the answers of the others, so its skills are reported as unknown.
     *
     * @param sourceId the source the skills were installed from
     * @param records the installation records of these skills
     * @param sources the configured sources
     * @return the update status of each skill, in the order of the records
     */
    private List<Map<String, Object>> updatesOf(String sourceId, List<Map<String, Object>> records,
            SkillSources sources) {
        String checkedAt = SkillInstallations.now();
        SkillHub hub;
        try {
            hub = hub(sources.require(sourceId, SkillSource.CHECK_UPDATES));
        } catch (SourceFailure failure) {
            return UpdateStatus.unknown(records, failure.codeOr(UpdateStatus.CODE_FAILED), checkedAt);
        }
        try {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> record : records) {
                items.add(UpdateStatus.of(record, hub.find(HubValues.text(record.get(SKILL_ID))), checkedAt));
            }
            return items;
        } catch (SourceFailure failure) {
            log.warn("Skill update check failed, source_id={} reason={}", sourceId, failure.getMessage());
            return UpdateStatus.unknown(records, UpdateStatus.CODE_FAILED, checkedAt);
        }
    }

    private static Optional<String> wrongText(Map<String, Object> params, String... keys) {
        return List.of(keys).stream()
                .filter(key -> params.get(key) != null && !(params.get(key) instanceof String)).findFirst();
    }

    private static Map<String, Object> installed(Map<String, Object> skill) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put("skill", skill);
        return result;
    }

    private static Map<String, Object> failure(String code, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, false);
        result.put("error_code", code);
        result.put("error_message", SkillInstallations.limited(message, MAX_MESSAGE_LENGTH));
        return result;
    }
}
