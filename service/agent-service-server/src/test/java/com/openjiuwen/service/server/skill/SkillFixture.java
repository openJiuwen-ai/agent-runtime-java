/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The directories of one user, and helpers to fill them.
 *
 * @since 2026-12-23
 */
final class SkillFixture {

    final Path skills;
    final Path builtin;
    final Path legacy;
    final SkillStore store;

    SkillFixture(Path home) {
        skills = home.resolve("profile/agent/workspace/skills");
        builtin = home.resolve("agent/skills-java");
        legacy = home.resolve("skills");
        store = new SkillStore(skills, builtin, legacy);
    }

    /** Writes a skill directory. */
    static Path skill(Path root, String directory, String name, String body) throws IOException {
        return file(root.resolve(directory).resolve("SKILL.md"), document(name, body)).getParent();
    }

    static String document(String name, String body) {
        return "---\nname: " + name + "\ndescription: About " + name + "\n---\n" + body + "\n";
    }

    static Path file(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    /** Writes a zip file from pairs of entry name and text. */
    static Path zip(Path file, String... entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(file))) {
            for (int index = 0; index < entries.length; index += 2) {
                output.putNextEntry(new ZipEntry(entries[index]));
                output.write(entries[index + 1].getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return file;
    }

    /** Creates a symbolic link, or skips the test where the platform forbids it. */
    static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }
    }

    Path ledger() {
        return skills.resolve("skills_state.json");
    }

    /** Names in the directory that holds the skills directory; a staging directory left behind shows up here. */
    List<String> workspaceEntries() throws IOException {
        try (Stream<Path> children = Files.list(skills.getParent())) {
            return children.map(child -> child.getFileName().toString()).sorted().toList();
        }
    }

    static String readString(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
