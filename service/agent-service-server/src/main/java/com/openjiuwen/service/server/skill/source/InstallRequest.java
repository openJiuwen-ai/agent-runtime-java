/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import java.util.Map;

/**
 * What {@code skills.source.install} and {@code skills.update} ask for.
 *
 * @param sourceId the source
 * @param skillId identifier of the skill in the source
 * @param versionId identifier of the version
 * @param isForced whether an installed version may be replaced
 * @param displayName title of the card the user clicked, empty when unknown
 * @param version version on the card, used when the hub gives none
 * @param author author on the card, used when the hub gives none
 * @param isUpdate whether the skill must still be installed when the package is there
 * @since 2026-12-28
 */
record InstallRequest(String sourceId, String skillId, String versionId, boolean isForced, String displayName,
        String version, String author, boolean isUpdate) {

    /**
     * Adds the texts of the card, which both RPCs may carry.
     *
     * @param sourceId the source
     * @param skillId identifier of the skill in the source
     * @param versionId identifier of the version
     * @param isForced whether an installed version may be replaced
     * @param params parameters of the request
     * @return the request
     */
    static InstallRequest of(String sourceId, String skillId, String versionId, boolean isForced,
            Map<String, Object> params) {
        return new InstallRequest(sourceId, skillId, versionId, isForced,
                SkillInstallations.limited(HubValues.text(params.get("display_name")), 200),
                SkillInstallations.limited(HubValues.text(params.get("version")), 100),
                SkillInstallations.limited(HubValues.text(params.get("author")), 200), false);
    }

    /**
     * Returns the request as an update of the installed skill.
     *
     * @return the request, which fails when the skill is uninstalled meanwhile
     */
    InstallRequest asUpdate() {
        return new InstallRequest(sourceId, skillId, versionId, true, displayName, version, author, true);
    }
}
