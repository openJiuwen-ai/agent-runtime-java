/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.adapters.agentcore.harness.tools.SendFileToolkit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Tests for {@link SkillPackages#pack(Path, Path)}.
 */
class SkillPackTest {
    @TempDir
    Path directory;

    private Path draft;
    private Path target;

    @BeforeEach
    void createDraft() throws IOException {
        draft = Files.createDirectory(directory.resolve("draft-folder"));
        target = Files.createDirectory(directory.resolve("out"));
        write("SKILL.md", TestZip.SKILL);
    }

    @Test
    void pack_validDraft_writesEntriesBelowTheSkillNameAndUnpacksAgain() throws IOException {
        write("scripts/run.py", "print()");
        write("references/\u8bf4\u660e.md", "text");

        Path file = SkillPackages.pack(draft, target);

        assertThat(file).isEqualTo(target.resolve("demo.skill"));
        assertThat(entries(file)).containsExactly("demo/SKILL.md", "demo/references/\u8bf4\u660e.md",
                "demo/scripts/run.py");
        Path skill = SkillPackages.unpack(file, Files.createDirectory(directory.resolve("staging")));
        assertThat(SkillPackages.readManifest(skill).name()).isEqualTo("demo");
        assertThat(skill.resolve("scripts/run.py")).hasContent("print()");
        assertThat(skill.resolve("references/\u8bf4\u660e.md")).hasContent("text");
    }

    @Test
    void pack_buildProductsAndLinks_areLeftOut() throws IOException {
        Path outside = Files.writeString(directory.resolve("outside.txt"), "outside");
        for (String name : List.of("__pycache__/a.txt", "x/node_modules/a.js", ".git/config", "x/.DS_Store", "x/a.pyc",
                "x/kept.txt")) {
            write(name, "x");
        }
        link(draft.resolve("link.txt"), outside);
        link(draft.resolve("linked-folder"), directory);

        assertThat(entries(SkillPackages.pack(draft, target))).containsExactly("demo/SKILL.md", "demo/x/kept.txt");
    }

    @Test
    void pack_unchangedDraft_givesTheSamePackageAndLeavesNoTemporaryFile() throws IOException {
        byte[] first = Files.readAllBytes(SkillPackages.pack(draft, target));

        assertThat(Files.readAllBytes(SkillPackages.pack(draft, target))).isEqualTo(first);
        try (Stream<Path> files = Files.list(target)) {
            assertThat(files).containsExactly(target.resolve("demo.skill"));
        }
    }

    @Test
    void pack_linkedSkillFile_isNotFollowed() throws IOException {
        Path other = Files.writeString(directory.resolve("other.md"), TestZip.SKILL);
        Files.delete(draft.resolve("SKILL.md"));
        link(draft.resolve("SKILL.md"), other);

        assertThat(refused().detailKey()).isEqualTo("skills.errors.uploadMissingSkillMd");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Demo", "my skill", "a--b", "-a", "a-", "a_b", "\u5468\u62a5",
        "a1234567890123456789012345678901234567890123456789012345678901234"})
    void pack_nameAgainstTheAuthoringRules_isRefused(String name) throws IOException {
        write("SKILL.md", "---\nname: \"" + name + "\"\ndescription: text\n---\n");

        SkillPackageException error = refused();

        assertThat(error.code()).isEqualTo("SKILL_INVALID_METADATA");
        assertThat(error).hasMessageContaining("lowercase letters");
    }

    @Test
    void pack_descriptionAgainstTheAuthoringRules_isRefused() throws IOException {
        write("SKILL.md", "---\nname: demo\ndescription: use <b>\n---\n");
        assertThat(refused()).hasMessageContaining("must not contain < or >");

        write("SKILL.md", "---\nname: demo\ndescription: " + "x".repeat(1025) + "\n---\n");
        assertThat(refused()).hasMessageContaining("longer than 1024");
    }

    @Test
    void pack_packageAboveTheDeliveryLimit_isRefusedAndNothingIsWritten() throws IOException {
        byte[] random = new byte[5 * 1024 * 1024];
        new Random(1).nextBytes(random);
        Files.write(draft.resolve("data.bin"), random);

        assertThat(refused().code()).isEqualTo("SKILL_FILE_TOO_LARGE");
        assertThat(SkillPackageWriter.MAX_PACKAGE_BYTES).isLessThanOrEqualTo(SendFileToolkit.MAX_FILE_BYTES);
    }

    @Test
    void pack_draftTheImportWouldRefuse_isRefused() throws IOException {
        write(".archive/index.json", "{}");

        assertThat(refused().code()).isEqualTo("SKILL_RESERVED_PATH");
    }

    @ParameterizedTest
    @ValueSource(strings = {".env", "conf/.env.local", "certs/server.pem", "id.key", ".ssh/config", "apiconfig.json"})
    void pack_privateFile_isRefused(String name) throws IOException {
        write(name, "secret-value");

        SkillPackageException error = refused();

        assertThat(error.code()).isEqualTo("SKILL_UNSAFE_PATH");
        assertThat(error).hasMessageContaining(name).hasMessageNotContaining("secret-value");
    }

    private void write(String name, String content) throws IOException {
        Path file = draft.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private SkillPackageException refused() throws IOException {
        SkillPackageException error = catchThrowableOfType(() -> SkillPackages.pack(draft, target),
                SkillPackageException.class);
        assertThat(error).isNotNull();
        try (Stream<Path> files = Files.list(target)) {
            assertThat(files).isEmpty();
        }
        return error;
    }

    private static List<String> entries(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            return zip.stream().map(ZipEntry::getName).toList();
        }
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }
    }
}
