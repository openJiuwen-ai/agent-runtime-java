/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Verifies which records and directories {@link SkillStore#install(SkillInstall)} takes over.
 *
 * @since 2026-12-28
 */
class SkillStoreReplaceTest {

    @TempDir
    Path home;

    @Test
    void install_orphanedRecordOfTheName_isNotInherited() throws IOException {
        SkillFixture fixture = new SkillFixture(home);
        SkillFixture.file(fixture.ledger(), """
                {"installed_plugins": [{"name": "demo", "entity_dir": "demo", "source_type": "prebuilt",
                "skill_id": "asset-1", "origin": "https://x/demo.zip"}], "local_skills": [],
                "skill_configs": {"demo": {"enabled": false}}, "kept": 1}""");

        fixture.store.install(SkillFixture.zip(home.resolve("demo.zip"), "SKILL.md",
                SkillFixture.document("demo", "Mine")), copy -> true, "file-api:upload", false, "EXISTS");

        assertThat(fixture.store.list()).filteredOn(skill -> "demo".equals(skill.get("name"))).singleElement()
                .satisfies(skill -> assertThat(skill).containsEntry("source_type", "user")
                        .containsEntry("removable", true).containsEntry("enabled", true)
                        .containsEntry("origin", "file-api:upload"));
        assertThat(fixture.store.installations()).isEmpty();
        assertThat(SkillFixture.readString(fixture.ledger())).contains("kept").doesNotContain("asset-1");
        fixture.store.uninstall("demo", "");
        assertThat(fixture.skills.resolve("demo")).doesNotExist();
    }

    @Test
    void install_replacedNameInAnotherSpelling_keepsTheNameOfTheEntry() throws IOException {
        SkillFixture fixture = new SkillFixture(home);
        SkillFixture.skill(fixture.skills, "demo", "demo", "Old");
        assumeTrue(Files.exists(fixture.skills.resolve("DEMO")), "the file system tells cases apart");

        Map<String, Object> installed = fixture.store.install(new SkillInstall(SkillFixture.zip(
                home.resolve("demo.zip"), "SKILL.md", SkillFixture.document("demo", "New")), copy -> true, null,
                Map.of("source_type", "user"), "DEMO", true, "EXISTS"));

        assertThat(installed).containsEntry("name", "demo");
        assertThat(fixture.skills.resolve("demo").toRealPath()).hasFileName("demo");
        assertThat(fixture.store.installations()).singleElement()
                .satisfies(record -> assertThat(record).containsEntry("name", "demo"));
    }
}
