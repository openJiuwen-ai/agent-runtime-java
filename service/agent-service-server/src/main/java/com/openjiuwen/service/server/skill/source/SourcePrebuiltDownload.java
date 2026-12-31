/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.PrebuiltSkillDownload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.function.Function;

/**
 * Downloads the prebuilt skills of one instance from its sources.
 *
 * @since 2026-12-28
 */
final class SourcePrebuiltDownload implements PrebuiltSkillDownload {
    private static final Logger log = LoggerFactory.getLogger(SourcePrebuiltDownload.class);

    private final SkillSources sources;
    private final Function<SkillSource, SkillHub> hubs;

    /**
     * Creates the access.
     *
     * @param sources sources of the instance
     * @param hubs opens the access to a source
     */
    SourcePrebuiltDownload(SkillSources sources, Function<SkillSource, SkillHub> hubs) {
        this.sources = sources;
        this.hubs = hubs;
    }

    @Override
    public Download fetch(String sourceId, String skillId, String versionId, Path directory) {
        SkillHub.Download download = hubs.apply(sources.require(sourceId, SkillSource.GET_ARTIFACT))
                .download(skillId, versionId, directory);
        SkillArtifact artifact = download.artifact();
        return new Download(download.file(), artifact.version(), artifact.author(), artifact.fingerprint(),
                download.verification());
    }

    @Override
    public String authorOf(String sourceId, String skillId) {
        try {
            return hubs.apply(sources.require(sourceId, SkillSource.SEARCH)).find(skillId)
                    .map(candidate -> HubValues.text(candidate.metadata().get("owner_display_name"))).orElse("");
        } catch (SourceFailure failure) {
            // The author is only shown, so the installation goes on without it.
            log.warn("Author of a prebuilt skill not found, source_id={} skill_id={} reason={}", sourceId, skillId,
                    failure.getMessage());
            return "";
        }
    }
}
