/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.tools.skills.SkillDescriptor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Proves with the real {@link SkillUseRail} that an unpacked skill reaches the model with the name and description
 * its author wrote as YAML.
 */
class SkillFrontMatterForAgentCoreTest {
    @TempDir
    Path directory;

    static Stream<String> frontMatters() {
        return Stream.of(
                "name: demo\ndescription: Plain text\n",
                "name: demo\ndescription: >-\n  Folded text\n  over lines: two\n\n  and a paragraph\n",
                "name: demo\ndescription: |\n  # Literal\n  ---\n  name: not the name\n",
                "name: demo\ndescription: first line\n  second line\nlicense: MIT\n",
                "name: demo # the name\ndescription: text # a comment\n",
                "\"name\": demo\n'description': text\n",
                "name: 'it''s'\ndescription: 'Say \"hi\": loud'\n",
                "name: demo\ndescription: \"tab\\tand \\\"quotes\\\"\"\n",
                "name: demo\ndescription: \"It's a \\\"quoted\\\" text\"\n",
                "name: demo\ndescription: text\nmetadata:\n  name: nested\n  description: nested too\n",
                "name: demo\nnotes: |\n  text\n  ---\n  more\ndescription: text\n",
                "{name: demo, description: 'in one line', tags: [a, b]}\n",
                "  name: demo\n  description: >\n    indented\n    mapping\n",
                "name: \"2024\"\ndescription: \"yes\"\n",
                "name: >-\n  demo\ndescription: \u4e2d\u6587\uff1a\u8bf4\u660e \ud83d\ude00\n");
    }

    @ParameterizedTest
    @MethodSource("frontMatters")
    void unpack_anyYamlStyle_railReadsWhatYamlSays(String front) throws IOException {
        for (String text : List.of("---\n" + front + "---\nBody: x\n---\nend",
                "\r\n---\r\n" + front.replace("\n", "\r\n") + "---\r\nBody\r\n")) {
            Path source = Files.createDirectories(directory.resolve("source"));
            Files.writeString(source.resolve("SKILL.md"), text);
            SkillManifest written = SkillPackages.readManifest(source);

            Path installed = unpacked(text);
            SkillManifest manifest = SkillPackages.readManifest(installed);
            SkillDescriptor seen = seenByTheRail(installed);

            assertThat(manifest.name()).isEqualTo(written.name());
            assertThat(manifest.description()).isEqualTo(written.description().replaceAll("\\s*[\\n\\t]+\\s*", " "));
            assertThat(manifest.body()).isEqualTo(written.body());
            assertThat(manifest.frontMatter().keySet()).isEqualTo(written.frontMatter().keySet());
            assertThat(seen.name()).isEqualTo(manifest.name());
            assertThat(seen.description()).isEqualTo(manifest.description());
        }
    }

    @Test
    void unpack_valueWithBothQuotesAndColon_keepsYamlExactAndDoublesTheQuoteForTheRail() throws IOException {
        Path installed = unpacked("---\nname: demo\ndescription: |\n  Use when: the user says \"don't\"\n---\n");

        assertThat(SkillPackages.readManifest(installed).description())
                .isEqualTo("Use when: the user says \"don't\"");
        assertThat(seenByTheRail(installed).description()).isEqualTo("Use when: the user says \"don''t\"");
    }

    @Test
    void unpack_readableFrontMatter_isNotTouched() throws IOException {
        String text = "---  \nname:   demo\n# a comment\ndescription: 'text'\nmetadata:\n  tags: >\n    x\n"
                + "---\n\nBody  \n";

        assertThat(Files.readString(unpacked(text).resolve("SKILL.md"))).isEqualTo(text);
    }

    @Test
    void unpack_misreadFrontMatter_hasEveryEntryOnOneLineAndKeepsTheBody() throws IOException {
        Path installed = unpacked("---\nname: demo # c\n\n# about\ndescription: >-\n  one\n  two\n"
                + "metadata:\n  name: nested\n---\nBody\n");

        assertThat(Files.readString(installed.resolve("SKILL.md"))).isEqualTo("---\nname: \"demo\"\n"
                + "description: \"one two\"\nmetadata: {\"name\":\"nested\"}\n---\nBody\n");
    }

    @Test
    void unpack_invalidFrontMatter_isLeftForReadManifest() throws IOException {
        String text = "---\nname: demo\ndescription: a: b\n---\n";

        assertThat(Files.readString(unpacked(text).resolve("SKILL.md"))).isEqualTo(text);
    }

    private Path unpacked(String text) throws IOException {
        Path root = Files.createTempDirectory(directory, "root");
        Path archive = new TestZip().file("demo/SKILL.md", text).writeTo(root.resolve("demo.zip"));
        return SkillPackages.unpack(archive, Files.createDirectory(root.resolve("skills")));
    }

    private static SkillDescriptor seenByTheRail(Path skill) {
        SkillUseRail rail = new SkillUseRail(List.of(skill.getParent().toString()), SkillUseRail.SKILL_MODE_ALL);
        rail.reloadSkills();
        assertThat(rail.getSkillsMeta()).hasSize(1);
        return rail.getSkillsMeta().get(0);
    }
}
