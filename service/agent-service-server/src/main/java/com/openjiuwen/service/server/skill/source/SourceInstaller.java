/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillManifest;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.server.skill.FileTrees;
import com.openjiuwen.service.server.skill.SkillInstall;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Installs one version of a skill from a source, new or in the place of the installed one.
 *
 * @since 2026-12-28
 */
final class SourceInstaller {
    private static final Logger log = LoggerFactory.getLogger(SourceInstaller.class);
    private static final String CODE_CONFLICT = "skill_name_conflict";
    private static final String CODE_INVALID_PACKAGE = "invalid_package";

    private final SkillHub hub;
    private final SkillStore store;

    /**
     * Creates the installer.
     *
     * @param hub access to the source
     * @param store the skills of the user
     */
    SourceInstaller(SkillHub hub, SkillStore store) {
        this.hub = hub;
        this.store = store;
    }

    /**
     * Downloads, checks and installs a version. After a failure the installed skills are as before.
     *
     * @param request what to install
     * @return the record of the installation
     * @throws IOException when no temporary directory can be created
     * @throws SourceFailure when the version cannot be installed
     */
    Map<String, Object> install(InstallRequest request) throws IOException {
        Path directory = Files.createTempDirectory("skill-source-");
        try {
            SkillHub.Download download = hub.download(request.skillId(), request.versionId(), directory);
            Path content = Files.createDirectory(directory.resolve("content"));
            try {
                Path skill = SkillPackages.unpack(download.file(), content);
                SkillManifest manifest = SkillPackages.readPublishedManifest(skill);
                return store.exclusively(() -> commit(request, download, skill, manifest));
            } catch (SkillPackageException error) {
                String message = "skills.errors.uploadMissingSkillMd".equals(error.detailKey())
                        ? "downloaded content is missing SKILL.md" : error.getMessage();
                throw new SourceFailure(CODE_INVALID_PACKAGE, message, error);
            }
        } finally {
            delete(directory);
        }
    }

    private Map<String, Object> commit(InstallRequest request, SkillHub.Download download, Path skill,
            SkillManifest manifest) {
        String name = manifest.name();
        List<Map<String, Object>> records = store.installations();
        Map<String, Object> previous = SkillInstallations.find(records, request.sourceId(), request.skillId())
                .orElse(Map.of());
        if (request.isUpdate() && previous.isEmpty()) {
            throw new SourceFailure("skill_not_found", "installed SkillRef was not found");
        }
        requireAllowed(request, name, previous, records);
        String version = firstGiven(download.artifact().version(), request.version(),
                HubValues.text(manifest.frontMatter().get("version")), request.versionId());
        try {
            store.install(new SkillInstall(skill, copy -> true, null,
                    SkillInstallations.record(previous, name, request, download, version),
                    previous.isEmpty() ? null : SkillInstallations.directoryOf(previous), !previous.isEmpty(),
                    CODE_CONFLICT));
        } catch (SkillPackageException error) {
            throw refused(error, name);
        }
        log.info("Skill installed from a source, skill={} source_id={} version_id={}", name, request.sourceId(),
                request.versionId());
        return SkillInstallations.find(store.installations(), request.sourceId(), request.skillId())
                .orElseThrow(() -> new SourceFailure(null, "the skill was removed during its installation"));
    }

    private static void requireAllowed(InstallRequest request, String name, Map<String, Object> previous,
            List<Map<String, Object>> records) {
        if (!previous.isEmpty() && !request.isForced()) {
            String installed = HubValues.text(previous.get("name"));
            throw new SourceFailure("skill_already_installed", "skill " + (installed.isEmpty() ? name : installed)
                    + " is already installed from " + request.sourceId());
        }
        boolean isNameTaken = records.stream().anyMatch(record -> !record.equals(previous)
                && HubValues.text(record.get("name")).equals(name));
        if (isNameTaken) {
            throw new SourceFailure(CODE_CONFLICT, "skill name already installed: " + name);
        }
        String type = HubValues.text(previous.get("source_type"));
        if (!type.isEmpty() && !"user".equals(type)) {
            throw new SourceFailure(CODE_CONFLICT, "cannot overwrite " + type + " skill with user: " + name);
        }
    }

    private static String firstGiven(String... texts) {
        return List.of(texts).stream().filter(text -> !text.isEmpty()).findFirst().orElse("");
    }

    /**
     * The content has been validated before, so a refusal is about what is installed already.
     *
     * @param error the refusal of the skill store
     * @param name the name of the skill
     * @return the failure with the code and text of a source installation
     */
    private static SourceFailure refused(SkillPackageException error, String name) {
        return switch (error.code()) {
            case "SKILL_IS_BUILTIN", "SKILL_BUILTIN_READ_ONLY" -> new SourceFailure("skill_is_builtin",
                    "技能 " + name + " 是内置总目录，不可覆盖", error);
            case "SKILL_NAME_CONFLICT" -> new SourceFailure(CODE_CONFLICT,
                    "cannot overwrite prebuilt skill with user: " + name, error);
            case CODE_CONFLICT -> new SourceFailure(CODE_CONFLICT, "skill directory already exists: " + name, error);
            default -> new SourceFailure(CODE_INVALID_PACKAGE, error.getMessage(), error);
        };
    }

    private static void delete(Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException error) {
            log.warn("A temporary directory of a skill download remains, directory={}", directory, error);
        }
    }
}
