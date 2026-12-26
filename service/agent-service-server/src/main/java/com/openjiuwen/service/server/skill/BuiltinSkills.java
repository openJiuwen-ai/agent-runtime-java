/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * Extracts the skills shipped with this server.
 *
 * @since 2026-12-23
 */
public final class BuiltinSkills {

    private static final String RESOURCE_ROOT = "/skills/";

    /** Listed by name because the content of a directory inside a nested jar cannot be listed reliably. */
    private static final List<String> FILES = List.of("workswarm-builtin/SKILL.md",
            "workswarm-builtin/skill_display.md");

    private BuiltinSkills() {
    }

    /**
     * Writes the shipped skills to a directory this server owns, replacing older copies.
     *
     * @param directory the directory, created when missing
     */
    public static void extractTo(Path directory) {
        for (String name : FILES) {
            try {
                extract(name, directory);
            } catch (IOException error) {
                throw new UncheckedIOException("Cannot extract the builtin skill file " + name, error);
            }
        }
    }

    private static void extract(String name, Path directory) throws IOException {
        byte[] content;
        try (InputStream input = BuiltinSkills.class.getResourceAsStream(RESOURCE_ROOT + name)) {
            if (input == null) {
                throw new IOException("The resource is missing");
            }
            content = input.readAllBytes();
        }
        Path target = directory.resolve(name);
        Files.createDirectories(target.getParent());
        if (holds(target, content)) {
            return;
        }
        try {
            FileTrees.replaceFile(target, content, directory);
        } catch (IOException error) {
            // On Windows a second server that starts at the same time can block the replacement; its copy is as good.
            if (!holds(target, content)) {
                throw error;
            }
        }
    }

    private static boolean holds(Path file, byte[] content) throws IOException {
        return Files.isRegularFile(file) && Arrays.equals(Files.readAllBytes(file), content);
    }
}
