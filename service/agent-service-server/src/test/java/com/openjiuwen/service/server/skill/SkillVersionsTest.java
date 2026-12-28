/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Covers the checksum of a skill, which the Python kernel must compute alike, and the renewal of a version.
 *
 * @since 2026-12-28
 */
class SkillVersionsTest {

    /** Computed with {@code compute_content_checksum} of the Python kernel over the files of the first test. */
    private static final String PYTHON_CHECKSUM = "c3a5d4732a387a06f8532fa88f5a0d9159f46eee39599bc7805e301ebb63a99a";

    @TempDir
    Path home;

    @Test
    void checksum_sameFiles_equalsThatOfThePythonKernel() throws IOException {
        fill(home);

        assertThat(SkillVersions.checksum(home)).isEqualTo(PYTHON_CHECKSUM);
    }

    @Test
    void checksum_derivedFilesArchiveAndLinks_areIgnored() throws IOException {
        fill(home.resolve("skill"));
        SkillFixture.file(home.resolve("skill/.archive/versions/index.json"), "{}");
        SkillFixture.file(home.resolve("skill/scripts/__pycache__/run.txt"), "compiled");
        SkillFixture.file(home.resolve("skill/scripts/run.PYC"), "compiled");
        SkillFixture.link(home.resolve("skill/link.md"), home.resolve("skill/SKILL.md"));

        assertThat(SkillVersions.checksum(home.resolve("skill"))).isEqualTo(PYTHON_CHECKSUM);
        assertThat(SkillVersions.checksum(home.resolve("missing"))).isNotEqualTo(PYTHON_CHECKSUM);
    }

    @Test
    void touch_knownVersion_renewsOnlyItsEntry() throws IOException {
        fill(home.resolve(".archive/versions/content/id-1"));
        Path index = SkillFixture.file(home.resolve(".archive/versions/index.json"), """
                {"current_version": "v2", "installed_asset_id": "a", "future": {"key": 1}, "versions": [
                 {"version": "v1", "storage_id": "id-1", "source": "skillhub", "created_at": "c1", "updated_at": "u1"},
                 {"version": "v2", "storage_id": "id-2", "source": "skillhub", "created_at": "c2", "updated_at": "u2"}],
                 "updated_at": "old"}""");

        SkillVersions.of(home).touch("v1", "now");

        JsonNode written = new ObjectMapper().readTree(Files.readAllBytes(index));
        assertThat(written.path("versions").get(0)).isEqualTo(new ObjectMapper().readTree("{\"version\": \"v1\", "
                + "\"storage_id\": \"id-1\", \"source\": \"skillhub\", \"created_at\": \"c1\", "
                + "\"updated_at\": \"now\", \"checksum_sha256\": \"" + PYTHON_CHECKSUM + "\"}"));
        assertThat(written.path("versions").get(1).path("updated_at").asText()).isEqualTo("u2");
        assertThat(written.path("current_version").asText()).isEqualTo("v2");
        assertThat(written.path("future").path("key").asInt()).isEqualTo(1);
        assertThat(written.path("schema_version").asInt()).isEqualTo(2);
        assertThat(written.path("updated_at").asText()).isEqualTo("now");
    }

    @Test
    void touch_unknownVersionOrMissingCopy_changesNothing() throws IOException {
        Path index = SkillFixture.file(home.resolve(".archive/versions/index.json"),
                "{\"versions\": [{\"version\": \"v1\", \"storage_id\": \"gone\"}]}");
        String before = Files.readString(index);

        for (String version : new String[] {"v1", "v9"}) {
            assertThatThrownBy(() -> SkillVersions.of(home).touch(version, "now"))
                    .isInstanceOfSatisfying(SkillPackageException.class,
                            error -> assertThat(error.code()).isEqualTo("SKILL_VERSION_NOT_FOUND"));
        }
        assertThat(index).hasContent(before);
    }

    private static void fill(Path directory) throws IOException {
        SkillFixture.file(directory.resolve("SKILL.md"), "# text\n");
        SkillFixture.file(directory.resolve("a/b.txt"), "b");
        SkillFixture.file(directory.resolve("a.txt"), "a");
        SkillFixture.file(directory.resolve("\uFF21.md"), "wide");
        SkillFixture.file(directory.resolve("\uD83D\uDE00.md"), "beyond the basic plane");
    }
}
