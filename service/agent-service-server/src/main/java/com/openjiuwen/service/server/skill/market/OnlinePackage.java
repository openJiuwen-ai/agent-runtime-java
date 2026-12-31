/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.server.skill.SkillInstall;
import com.openjiuwen.service.server.skill.SkillStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A downloaded package that has passed the checks of an uploaded one and can be installed.
 *
 * @param directory directory with {@code SKILL.md}
 * @param name name the package declares
 * @since 2026-12-28
 */
record OnlinePackage(Path directory, String name) {
    /** Code of an installation that would replace a skill without permission. */
    static final String CODE_INSTALLED = "SKILL_ALREADY_EXISTS";

    private static final String MISSING_SKILL_MD = "skills.errors.uploadMissingSkillMd";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSxxx",
            Locale.ROOT);

    /**
     * Unpacks and checks a package.
     *
     * @param archive zip file
     * @param workDirectory directory of this installation
     * @return the package
     * @throws IOException when no directory can be created
     * @throws SkillPackageException when the package is unsafe, too large or holds no valid skill
     */
    static OnlinePackage open(Path archive, Path workDirectory) throws IOException {
        Path directory = SkillPackages.unpack(archive, Files.createTempDirectory(workDirectory, "skill"));
        return new OnlinePackage(directory, SkillPackages.readManifest(directory).name());
    }

    /**
     * Tells whether a package was refused because it holds no {@code SKILL.md}.
     *
     * @param error the refusal
     * @return true for a package without a skill
     */
    static boolean isWithoutSkill(SkillPackageException error) {
        return MISSING_SKILL_MD.equals(error.detailKey());
    }

    /**
     * Installs the package and records its origin as the Python kernel does.
     *
     * @param store the skills of the user
     * @param origin where the package comes from
     * @param target directory name to install to, null to use the declared name
     * @param isOverwrite whether an installed skill may be replaced
     * @return directory name of the installed skill
     * @throws SkillPackageException when the skill may not be installed
     */
    String install(SkillStore store, Origin origin, String target, boolean isOverwrite) {
        Map<String, Object> local = new LinkedHashMap<>();
        Map<String, Object> installation = new LinkedHashMap<>();
        if (origin.displayName() != null) {
            local.put("display_name", origin.displayName());
            installation.put("display_name", origin.displayName());
        }
        String now = TIME.format(OffsetDateTime.now(ZoneOffset.UTC));
        local.put("origin", origin.address());
        local.put("source", origin.market());
        local.put("installed_at", now);
        installation.put("marketplace", origin.market());
        installation.put("commit", "");
        installation.put("source", origin.market());
        installation.put("installed_at", now);
        // Python drops the version of a market skill from this record and adds the flag.
        installation.put("enabled", true);
        return store.install(new SkillInstall(directory, archive -> true, local, installation, target, isOverwrite,
                CODE_INSTALLED)).get("name").toString();
    }

    /**
     * Where a package comes from, as it is recorded for the installed skill.
     *
     * @param market name of the market
     * @param address address of the skill, or the market and the name it has there
     * @param displayName name the market shows, null to record none
     */
    record Origin(String market, String address, String displayName) {
    }
}
