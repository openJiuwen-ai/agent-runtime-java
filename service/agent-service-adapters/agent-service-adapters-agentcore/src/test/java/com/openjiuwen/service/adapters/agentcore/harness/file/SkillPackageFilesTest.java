/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.file;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Tests which delivered files are shown as skill packages. */
class SkillPackageFilesTest {

    @TempDir
    Path directory;

    @Test
    void isSkillPackage_skillExtension_acceptedByName() {
        assertThat(SkillPackageFiles.isSkillPackage(Path.of("/absent/a.skill"))).isTrue();
        assertThat(SkillPackageFiles.isSkillPackage(Path.of("/absent/A.Skill.ZIP"))).isTrue();
        assertThat(SkillPackageFiles.isSkillPackage(Path.of("/absent/a.skill.txt"))).isFalse();
        assertThat(SkillPackageFiles.isSkillPackage(Path.of("/absent/a.zip"))).isFalse();
    }

    @Test
    void isSkillPackage_archive_manifestAtMostOneLevelDown() throws IOException {
        assertThat(archive("SKILL.md")).isTrue();
        assertThat(archive("readme.txt", "demo/skill.MD")).isTrue();
        assertThat(archive("./demo/SKILL.md")).isTrue();
        assertThat(archive("demo\\SKILL.md")).isTrue();
        assertThat(archive("a/b/SKILL.md")).isFalse();
        assertThat(archive("demo/MY-SKILL.md")).isFalse();
        assertThat(archive("readme.txt")).isFalse();
    }

    @Test
    void isSkillPackage_entryNamesInAnotherEncoding_manifestIsFound() throws IOException {
        assertThat(archive(Charset.forName("GBK"), "\u6280\u80fd/\u8bf4\u660e.txt", "\u6280\u80fd/SKILL.md")).isTrue();
    }

    @Test
    void isSkillPackage_brokenArchive_false() throws IOException {
        assertThat(SkillPackageFiles.isSkillPackage(Files.writeString(directory.resolve("x.zip"), "no zip"))).isFalse();
    }

    private boolean archive(String... names) throws IOException {
        return archive(StandardCharsets.UTF_8, names);
    }

    private boolean archive(Charset charset, String... names) throws IOException {
        Path file = directory.resolve("package.zip");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(file), charset)) {
            for (String name : names) {
                output.putNextEntry(new ZipEntry(name));
                output.closeEntry();
            }
        }
        return SkillPackageFiles.isSkillPackage(file);
    }
}
