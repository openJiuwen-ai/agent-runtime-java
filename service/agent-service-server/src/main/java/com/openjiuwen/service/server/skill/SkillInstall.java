/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * What {@link SkillStore#install(SkillInstall)} installs and how it is recorded.
 *
 * @param content a zip package, never changed, or a directory with {@code SKILL.md} the caller has prepared for this
 *     call only; it is copied and stays the property of the caller
 * @param isGenuine confirms the private copy of a zip package before it is unpacked; not asked for a directory
 * @param localRecord keys to write into the record of {@code local_skills}, null to leave that list alone
 * @param installation keys to write into the record of {@code installed_plugins}, null to leave that list alone
 * @param replaces directory name of the installed skill this one takes the place of, null to find it by the skill name
 * @param isOverwrite whether an installed skill may be replaced
 * @param conflictCode business code when a skill exists and may not be replaced
 * @since 2026-12-28
 */
public record SkillInstall(Path content, Predicate<Path> isGenuine, Map<String, Object> localRecord,
        Map<String, Object> installation, String replaces, boolean isOverwrite, String conflictCode) {

    public SkillInstall {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(isGenuine, "isGenuine");
        Objects.requireNonNull(conflictCode, "conflictCode");
    }
}
