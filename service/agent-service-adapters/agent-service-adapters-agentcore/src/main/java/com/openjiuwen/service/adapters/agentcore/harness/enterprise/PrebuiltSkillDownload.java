/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.nio.file.Path;
import java.util.Map;

/**
 * Downloads prebuilt skills that name a skill source instead of an address. The server supplies it, because it owns the
 * skill sources.
 *
 * @since 2026-12-28
 */
@FunctionalInterface
public interface PrebuiltSkillDownload {

    /** Access to no source at all; every download fails. */
    PrebuiltSkillDownload NONE = (sourceId, skillId, versionId, directory) -> {
        throw new IllegalStateException("skill source not found: " + sourceId);
    };

    /**
     * Downloads and checks one version of a skill.
     *
     * @param sourceId identifier of the source
     * @param skillId identifier of the skill in the source
     * @param versionId identifier of the version
     * @param directory existing directory that receives the package
     * @return the package
     * @throws RuntimeException when it cannot be downloaded or is not genuine; the message holds no credential
     */
    Download fetch(String sourceId, String skillId, String versionId, Path directory);

    /**
     * Looks up who published a skill, for a package that does not tell.
     *
     * @param sourceId identifier of the source
     * @param skillId identifier of the skill in the source
     * @return the author, empty when unknown
     */
    default String authorOf(String sourceId, String skillId) {
        return "";
    }

    /**
     * A downloaded package.
     *
     * @param archive the zip file
     * @param version version the user reads, empty when the source gives none
     * @param author author, empty when the source gives none
     * @param fingerprint fingerprint of the content, empty when the source gives none
     * @param verification what the installation record keeps about the signature, null for an unsigned package
     */
    record Download(Path archive, String version, String author, String fingerprint,
            Map<String, Object> verification) {
    }
}
