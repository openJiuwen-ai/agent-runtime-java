/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link SkillPackages#readManifest(Path)} and {@link SkillPackages#validateName(String)}.
 */
class SkillManifestTest {
    @TempDir
    Path skill;

    @Test
    void readManifest_yamlFrontMatter_returnsValuesAndBody() throws IOException {
        SkillManifest manifest = read("\n  \n---\nname: \" weekly report \"\ndescription: >-\n  Writes the\n  report.\n"
                + "license: MIT\nmetadata:\n  tags: [a, b]\n---\n\n# Steps\n\ntext\n");

        assertThat(manifest.name()).isEqualTo("weekly report");
        assertThat(manifest.description()).isEqualTo("Writes the report.");
        assertThat(manifest.frontMatter()).containsEntry("license", "MIT")
                .containsEntry("metadata", Map.of("tags", List.of("a", "b")));
        assertThat(manifest.body()).isEqualTo("# Steps\n\ntext");
    }

    @Test
    void readManifest_folderHasAnotherName_frontMatterDecides() throws IOException {
        Path folder = Files.createDirectory(skill.resolve("other-folder"));
        Files.writeString(folder.resolve("SKILL.md"), TestZip.SKILL);

        assertThat(SkillPackages.readManifest(folder).name()).isEqualTo("demo");
    }

    @Test
    void readManifest_windowsLineBreaks_areAccepted() throws IOException {
        SkillManifest manifest = read("---\r\nname: demo\r\ndescription: text\r\n---\r\nBody\r\n");

        assertThat(manifest.description()).isEqualTo("text");
        assertThat(manifest.body()).isEqualTo("Body");
    }

    @Test
    void readPublishedManifest_noDescription_isAcceptedWithAnEmptyOne() throws IOException {
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: a\nown: 1\n---\nBody\n");

        SkillManifest manifest = SkillPackages.readPublishedManifest(skill);

        assertThat(manifest.description()).isEmpty();
        assertThat(manifest.frontMatter()).containsEntry("own", 1);
        assertThat(manifest.body()).isEqualTo("Body");
        assertThat(failure().detailKey()).isEqualTo("skills.errors.invalidMetadataDescription");
    }

    @Test
    void readManifest_noSkillFile_isMissing() {
        SkillPackageException error = failure();

        assertThat(error.code()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(error.detailKey()).isEqualTo("skills.errors.uploadMissingSkillMd");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'# Title'                                      | frontmatterMissingHeader",
        "'---\nname: a\ndescription: b\n'               | frontmatterMissingHeader",
        "'text\n---\nname: a\ndescription: b\n---\n'    | frontmatterMissingHeader",
        "'---\nname: a\ndescription: b: c\n---\n'       | frontmatterInvalidYaml",
        "'---\nname: [a\n---\n'                         | frontmatterInvalidYaml",
        "'---\n- name\n---\n'                           | frontmatterNotObject",
        "'---\n---\n'                                   | frontmatterNotObject",
        "'---\ndescription: b\n---\n'                   | invalidMetadataName",
        "'---\nname: 12\ndescription: b\n---\n'         | invalidMetadataName",
        "'---\nname: \"  \"\ndescription: b\n---\n'     | invalidMetadataName",
        "'---\nname: a\n---\n'                          | invalidMetadataDescription",
        "'---\nname: a\ndescription:\n---\n'            | invalidMetadataDescription",
        "'---\nname: a\ndescription: [b]\n---\n'        | invalidMetadataDescription",
        "'---\nname: a/b\ndescription: b\n---\n'        | invalidMetadata"})
    void readManifest_invalidFrontMatter_reportsTheKeyOfTheWebUi(String text, String key) throws IOException {
        Files.writeString(skill.resolve("SKILL.md"), text);

        SkillPackageException error = failure();

        assertThat(error.code()).isEqualTo("SKILL_INVALID_METADATA");
        assertThat(error.detailKey()).isEqualTo("skills.errors." + key);
    }

    @Test
    void readManifest_invalidYaml_namesTheLineAndKeepsTheCause() throws IOException {
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: a\ndescription: b: secret\n---\n");

        SkillPackageException error = failure();

        assertThat(error).hasMessageContaining("(line 3)").hasMessageNotContaining("secret")
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void readManifest_notUtf8_isInvalidMetadata() throws IOException {
        Files.write(skill.resolve("SKILL.md"), "---\nname: a\ndescription: caf\u00e9\n---\n"
                .getBytes(StandardCharsets.ISO_8859_1));

        SkillPackageException error = failure();

        assertThat(error.code()).isEqualTo("SKILL_INVALID_METADATA");
        assertThat(error.detailParams()).containsEntry("error", "SKILL.md is not UTF-8 text");
    }

    @Test
    void readManifest_skillPack_isUnsupported() throws IOException {
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: a\ndescription: b\nkind: SkillPack\n---\n");

        SkillPackageException error = failure();

        assertThat(error.code()).isEqualTo("SKILL_OPERATION_UNSUPPORTED");
        assertThat(error.detailKey()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo", "My Skill", "\u5468\u62a5", "v1.2_x", "console", "it's #1"})
    void validateName_usableDirectoryName_isAccepted(String name) {
        assertThatCode(() -> SkillPackages.validateName(name)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", " a", "a ", ".", "..", "...", ".hidden", "a.", "a/b", "a\\b", "C:", "a<b", "a>b",
        "a\"b", "a|b", "a?b", "a*b", "a\tb", "a\u007f", "nul", "Com1.txt", "LPT9", "_internal", "a,b", "a;b"})
    void validateName_unusableName_isRejected(String name) {
        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.validateName(name),
                SkillPackageException.class);

        assertThat(error.code()).isEqualTo("SKILL_INVALID_METADATA");
        assertThat(error.detailKey()).isEqualTo("skills.errors.invalidMetadata");
        assertThat(error.detailParams()).containsKey("error");
    }

    @Test
    void validateName_length_isLimitedTo128Characters() {
        assertThatCode(() -> SkillPackages.validateName("a".repeat(128))).doesNotThrowAnyException();
        assertThat(catchThrowableOfType(() -> SkillPackages.validateName("a".repeat(129)),
                SkillPackageException.class)).isNotNull();
        assertThat(catchThrowableOfType(() -> SkillPackages.validateName(null),
                SkillPackageException.class)).isNotNull();
    }

    private SkillManifest read(String text) throws IOException {
        Files.writeString(skill.resolve("SKILL.md"), text);
        return SkillPackages.readManifest(skill);
    }

    private SkillPackageException failure() {
        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.readManifest(skill),
                SkillPackageException.class);
        assertThat(error).isNotNull();
        return error;
    }
}
