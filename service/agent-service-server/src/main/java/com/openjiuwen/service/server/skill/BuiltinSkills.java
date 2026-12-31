/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.hub.InterruptibleWaits;

import java.io.InterruptedIOException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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

    /** Longest time a file is written again while another server replaces it at the same time. */
    private static final Duration CONTENTION = Duration.ofSeconds(2);

    /** Time between two attempts to write a file that another server is replacing. */
    private static final Duration PAUSE = Duration.ofMillis(10);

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
        long giveUp = System.nanoTime() + CONTENTION.toNanos();
        while (true) {
            if (holds(target, content)) {
                return;
            }
            try {
                FileTrees.replaceFile(target, content, directory);
                return;
            } catch (IOException error) {
                // On Windows a second server that starts at the same time can block the replacement, or take
                // the file away while it is being replaced. Its copy is as good once it is written, and a copy
                // that was taken away is written again.
                if (System.nanoTime() >= giveUp) {
                    throw error;
                }
                pause();
            }
        }
    }

    private static boolean holds(Path file, byte[] content) {
        try {
            return Files.isRegularFile(file) && Arrays.equals(Files.readAllBytes(file), content);
        } catch (IOException unreadable) {
            // The file is being replaced right now.
            return false;
        }
    }

    private static void pause() throws IOException {
        // The wait leaves the interrupted status set, so the code that runs after this sees the interruption.
        InterruptibleWaits.pause(PAUSE);
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Interrupted while extracting the builtin skills");
        }
    }
}
