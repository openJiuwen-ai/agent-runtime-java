/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Tests for {@link SkillPackages#unpack(Path, Path)}, above all with hostile packages.
 */
class SkillUnpackTest {
    private static final int MEBIBYTE = 1024 * 1024;

    @TempDir
    Path directory;

    private Path archive;
    private Path staging;

    @BeforeEach
    void createDirectories() throws IOException {
        archive = directory.resolve("package.zip");
        staging = Files.createDirectory(directory.resolve("staging"));
    }

    @Test
    void unpack_skillAtTheRoot_returnsTheStagingDirectory() throws IOException {
        new TestZip().file("SKILL.md", TestZip.SKILL).directory("empty").file("scripts/run.py", "print()")
                .writeTo(archive);

        assertThat(SkillPackages.unpack(archive, staging)).isEqualTo(staging);
        assertThat(files()).containsExactly("SKILL.md", "scripts/run.py");
        assertThat(staging.resolve("empty")).isDirectory();
        assertThat(staging.resolve("SKILL.md")).hasContent(TestZip.SKILL);
    }

    @Test
    void unpack_skillBelowFolders_dropsWhatLiesBeside() throws IOException {
        new TestZip().file("repo/README.md", "x").file("repo/skills/demo/SKILL.md", TestZip.SKILL)
                .file("repo/skills/demo/a.txt", "a").file("repo/skills/demo-2.txt", "b").writeTo(archive);

        assertThat(SkillPackages.unpack(archive, staging)).isEqualTo(staging.resolve("repo/skills/demo"));
        assertThat(files()).containsExactly("repo/skills/demo/SKILL.md", "repo/skills/demo/a.txt");
    }

    @Test
    void unpack_nestedSkillFiles_belongToTheOuterSkill() throws IOException {
        new TestZip().file("demo/references/inner/SKILL.md", TestZip.SKILL).file("demo/SKILL.md", TestZip.SKILL)
                .writeTo(archive);

        assertThat(SkillPackages.unpack(archive, staging)).isEqualTo(staging.resolve("demo"));
        assertThat(files()).containsExactly("demo/SKILL.md", "demo/references/inner/SKILL.md");
    }

    @Test
    void unpack_severalIndependentSkills_isRefusedWithTheirNames() throws IOException {
        new TestZip().file("a/SKILL.md", TestZip.SKILL).file("b/c/SKILL.md", TestZip.SKILL).writeTo(archive);

        SkillPackageException error = refused("SKILL_INVALID_PACKAGE", "uploadUnpackFailed");

        assertThat(String.valueOf(error.detailParams().get("error"))).contains("2 skills (a, b/c)");
    }

    @Test
    void unpack_otherSpellingOfTheSkillFile_isUsedOnlyWithoutAnExactOne() throws IOException {
        new TestZip().file("demo/skill.md", TestZip.SKILL).writeTo(archive);
        SkillPackages.unpack(archive, staging);
        assertThat(files()).containsExactly("demo/SKILL.md");

        new TestZip().file("a/Skill.md", "notes").file("b/SKILL.md", TestZip.SKILL).writeTo(archive);
        Path other = Files.createDirectory(directory.resolve("other"));
        assertThat(SkillPackages.unpack(archive, other)).isEqualTo(other.resolve("b"));
    }

    @Test
    void unpack_macMetadata_isIgnored() throws IOException {
        new TestZip().file("demo/SKILL.md", TestZip.SKILL).file("demo/.DS_Store", "x")
                .file("__MACOSX/demo/._SKILL.md", "x").file("__MACOSX/SKILL.md", "x").writeTo(archive);

        SkillPackages.unpack(archive, staging);

        assertThat(files()).containsExactly("demo/SKILL.md");
    }

    @Test
    void unpack_backslashesAndDotSegments_areReadAsSeparators() throws IOException {
        new TestZip().file("./demo\\SKILL.md", TestZip.SKILL).file("demo\\\\a\\.\\b.txt", "b").writeTo(archive);

        assertThat(SkillPackages.unpack(archive, staging)).isEqualTo(staging.resolve("demo"));
        assertThat(files()).containsExactly("demo/SKILL.md", "demo/a/b.txt");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../evil.txt", "a/../../evil.txt", "a/..", "..\\evil.txt", "a\\..\\..\\evil.txt",
        "/tmp/evil.txt", "\\\\host\\share", "C:\\evil.txt", "c:evil.txt", "a/.. /evil.txt", "a/.../evil.txt",
        "a\0.txt", "__MACOSX/../../evil.txt"})
    void unpack_entryThatLeavesTheDirectory_isRefusedBeforeWriting(String name) throws IOException {
        new TestZip().file("SKILL.md", TestZip.SKILL).file(name, "evil").writeTo(archive);

        refused("SKILL_UNSAFE_PATH", "uploadUnsafePath");
    }

    @ParameterizedTest
    @CsvSource({"demo/a.txt, demo/A.TXT", "demo/a, demo/a/b.txt", "demo/a/b.txt, demo/a", "Demo/a.txt, demo/b.txt",
        "demo/a.txt, demo/a.txt.", "demo/caf\u00e9, demo/cafe\u0301"})
    void unpack_entriesThatShareAPath_areRefusedBeforeWriting(String first, String second) throws IOException {
        new TestZip().file("demo/SKILL.md", TestZip.SKILL).file(first, "1").file(second, "2").writeTo(archive);

        assertThat(refused("SKILL_INVALID_PACKAGE", "uploadUnpackFailed"))
                .hasMessageContaining("two entries share the name");
    }

    @Test
    void unpack_duplicateEntry_isRefused() throws IOException {
        byte[] zip = new TestZip().file("SKILL.md", TestZip.SKILL).file("one.txt", "1").file("two.txt", "2").bytes();
        Files.write(archive, TestZip.rename(zip, "two.txt", "one.txt"));

        assertThat(refused("SKILL_INVALID_PACKAGE", "uploadUnpackFailed"))
                .hasMessageContaining("two entries share the name one.txt");
    }

    @Test
    void unpack_symbolicLinkEntry_becomesAPlainFile() throws IOException {
        byte[] zip = new TestZip().file("SKILL.md", TestZip.SKILL).file("link", "/etc/passwd").bytes();
        Files.write(archive, TestZip.markAsLink(zip, "link"));

        SkillPackages.unpack(archive, staging);

        assertThat(Files.isRegularFile(staging.resolve("link"), LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(staging.resolve("link")).hasContent("/etc/passwd");
    }

    @ParameterizedTest
    @ValueSource(strings = {".archive/index.json", "demo/.archive/versions/1", "demo/.Archive/x"})
    void unpack_versionArchive_isReserved(String name) throws IOException {
        new TestZip().file("demo/SKILL.md", TestZip.SKILL).file(name, "x").writeTo(archive);

        refused("SKILL_RESERVED_PATH", "reservedArchivePath");
    }

    @Test
    void unpack_archiveFolderDeeperInTheSkill_isAllowed() throws IOException {
        new TestZip().file("SKILL.md", TestZip.SKILL).file("docs/.archive/x", "x").writeTo(archive);

        SkillPackages.unpack(archive, staging);

        assertThat(files()).containsExactly("SKILL.md", "docs/.archive/x");
    }

    @Test
    void unpack_noSkillFile_isRefused() throws IOException {
        new TestZip().file("README.md", "x").directory("SKILL.md").writeTo(archive);

        refused("SKILL_INVALID_PACKAGE", "uploadMissingSkillMd");
    }

    @Test
    void unpack_notAZip_isRefusedWithoutServerPaths() throws IOException {
        Files.writeString(archive, "plain text");
        assertThat(refused("SKILL_INVALID_PACKAGE", "uploadUnpackFailed").detailParams()).containsKey("error");

        Files.delete(archive);
        assertThat(refused("SKILL_INVALID_PACKAGE", "uploadUnpackFailed").getMessage())
                .doesNotContain(directory.toString());
    }

    @Test
    void unpack_damagedContent_isRefused() throws IOException {
        byte[] content = new byte[4000];
        new Random(1).nextBytes(content);
        byte[] zip = new TestZip().file("a.bin", content).file("SKILL.md", TestZip.SKILL).bytes();
        // Random data is stored almost unchanged, so this byte is content and only the checksum can tell.
        zip[2000] ^= 1;
        Files.write(archive, zip);

        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.unpack(archive, staging),
                SkillPackageException.class);
        assertThat(error.code()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(error).hasMessageContaining("a.bin is damaged");
    }

    @Test
    void unpack_packedFileTooLarge_isRefusedWithBothSizes() throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(archive.toFile(), "rw")) {
            file.setLength(51L * MEBIBYTE);
        }

        assertThat(refused("SKILL_FILE_TOO_LARGE", "skillPackageTooLarge").detailParams())
                .isEqualTo(Map.of("sizeMB", "51.0", "limitMB", "50.0"));
    }

    @Test
    void unpack_fileTooLarge_isRefusedByItsDeclaredSize() throws IOException {
        new TestZip().file("SKILL.md", TestZip.SKILL).file("big.bin", new byte[33 * MEBIBYTE]).writeTo(archive);

        assertThat(refused("SKILL_FILE_TOO_LARGE", "skillPackageSingleFileTooLarge").detailParams())
                .isEqualTo(Map.of("fileName", "big.bin", "sizeMB", "33.0", "limitMB", "32.0"));
    }

    @Test
    void unpack_headerDeclaresLess_isStoppedWhileInflating() throws IOException {
        byte[] zip = new TestZip().file("SKILL.md", TestZip.SKILL).file("big.bin", new byte[33 * MEBIBYTE]).bytes();
        Files.write(archive, TestZip.declareSize(zip, "big.bin", 10));

        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.unpack(archive, staging),
                SkillPackageException.class);

        assertThat(error.code()).isEqualTo("SKILL_FILE_TOO_LARGE");
        assertThat(error.detailKey()).isEqualTo("skills.errors.skillPackageSingleFileTooLargeStreaming");
        assertThat(error.detailParams()).isEqualTo(Map.of("fileName", "big.bin", "limitMB", "32.0"));
        assertThat(Files.size(staging.resolve("big.bin"))).isLessThanOrEqualTo(32L * MEBIBYTE);
    }

    @Test
    void unpack_totalTooLarge_isRefusedDeclaredAndInflated() throws IOException {
        TestZip builder = new TestZip().file("SKILL.md", TestZip.SKILL);
        for (int index = 0; index < 4; index++) {
            builder.file("big" + index, new byte[26 * MEBIBYTE]);
        }
        byte[] zip = builder.bytes();
        Files.write(archive, zip);
        assertThat(refused("SKILL_FILE_TOO_LARGE", "skillPackageUncompressedTooLarge").detailParams())
                .isEqualTo(Map.of("limitMB", "100.0"));

        for (int index = 0; index < 4; index++) {
            TestZip.declareSize(zip, "big" + index, 1);
        }
        Files.write(archive, zip);
        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.unpack(archive, staging),
                SkillPackageException.class);
        assertThat(error.detailKey()).isEqualTo("skills.errors.skillPackageUncompressedTooLarge");
    }

    @Test
    void unpack_tooManyFiles_isRefused() throws IOException {
        TestZip builder = new TestZip().file("SKILL.md", TestZip.SKILL);
        for (int index = 0; index < 5000; index++) {
            builder.file("f" + index, "");
        }
        builder.writeTo(archive);

        assertThat(refused("SKILL_FILE_TOO_LARGE", "uploadZipFileCountExceeded").detailParams())
                .isEqualTo(Map.of("limit", 5000));
    }

    @Test
    void unpack_tooManyIgnoredEntries_isRefused() throws IOException {
        TestZip builder = new TestZip().file("SKILL.md", TestZip.SKILL);
        for (int index = 0; index < 20_000; index++) {
            builder.file("__MACOSX/f" + index, "");
        }
        builder.writeTo(archive);

        refused("SKILL_FILE_TOO_LARGE", "uploadZipFileCountExceeded");
    }

    @Test
    void unpack_depth_isLimitedTo20Segments() throws IOException {
        new TestZip().file("SKILL.md", TestZip.SKILL).file("d/".repeat(19) + "f", "x").writeTo(archive);
        SkillPackages.unpack(archive, staging);
        assertThat(files()).hasSize(2);

        staging = Files.createDirectory(directory.resolve("second"));
        new TestZip().file("SKILL.md", TestZip.SKILL).file("d/".repeat(20) + "f", "x").writeTo(archive);
        assertThat(refused("SKILL_FILE_TOO_LARGE", "uploadZipDepthExceeded").detailParams())
                .isEqualTo(Map.of("limit", 20));
    }

    @Test
    void unpack_namesInTheChineseWindowsCodePage_areDecoded() throws IOException {
        new TestZip(Charset.forName("GBK")).file("\u5468\u62a5/SKILL.md", TestZip.SKILL).writeTo(archive);

        assertThat(SkillPackages.unpack(archive, staging)).isEqualTo(staging.resolve("\u5468\u62a5"));
    }

    private SkillPackageException refused(String code, String key) throws IOException {
        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.unpack(archive, staging),
                SkillPackageException.class);
        assertThat(error).isNotNull();
        assertThat(error.code()).isEqualTo(code);
        assertThat(error.detailKey()).isEqualTo("skills.errors." + key);
        assertThat(files()).as("nothing is written before every entry was checked").isEmpty();
        return error;
    }

    private List<String> files() throws IOException {
        try (Stream<Path> paths = Files.walk(staging)) {
            return paths.filter(path -> !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .map(path -> staging.relativize(path).toString().replace('\\', '/')).sorted().toList();
        }
    }
}
