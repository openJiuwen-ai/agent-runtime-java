/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

class WorkspacePathsTest {

    @TempDir
    Path home;

    @Test
    void theSameSpellingIsTheSameDirectory() throws IOException {
        Path directory = Files.createDirectories(home.resolve("profile/projects/session-1"));

        assertTrue(WorkspacePaths.sameDirectory(directory, directory));
        assertTrue(WorkspacePaths.sameDirectory(directory, home.resolve("profile/./projects/../projects/session-1")));
    }

    @Test
    void twoDirectoriesAreNotTheSameDirectory() throws IOException {
        Path one = Files.createDirectories(home.resolve("one"));
        Path other = Files.createDirectories(home.resolve("two"));

        assertFalse(WorkspacePaths.sameDirectory(one, other));
    }

    @Test
    void aMissingDirectoryIsNotTheSameAsAPresentOne() throws IOException {
        Path present = Files.createDirectories(home.resolve("present"));

        assertFalse(WorkspacePaths.sameDirectory(present, home.resolve("missing")));
        assertFalse(WorkspacePaths.sameDirectory(home.resolve("missing"), present));
    }

    @Test
    void aDirectoryReachedThroughAJunctionIsTheSameDirectory() throws IOException {
        assumeTrue(isWindows(), "junctions exist on Windows only");
        Path real = Files.createDirectories(home.resolve("profile/projects/session-1"));
        Path link = home.resolve("workspace");
        linkJunction(link, home.resolve("profile"));
        Path throughLink = link.resolve("projects/session-1");

        // the two spellings differ, and neither is normalized into the other
        assertFalse(throughLink.toAbsolutePath().normalize().equals(real.toAbsolutePath().normalize()));
        // the operating system resolves the junction, which is what a command runtime reports
        assertTrue(throughLink.toRealPath().equals(real.toRealPath()));

        assertTrue(WorkspacePaths.sameDirectory(throughLink, real));
        assertTrue(WorkspacePaths.sameDirectory(real, throughLink));
    }

    @Test
    void aDirectoryReachedThroughASymbolicLinkIsTheSameDirectory() throws IOException {
        Path real = Files.createDirectories(home.resolve("profile/projects/session-1"));
        Path link = home.resolve("workspace");
        try {
            Files.createSymbolicLink(link, home.resolve("profile"));
        } catch (IOException | UnsupportedOperationException noPrivilege) {
            assumeTrue(false, "symbolic links cannot be created here: " + noPrivilege);
        }
        Path throughLink = link.resolve("projects/session-1");

        assertFalse(throughLink.toAbsolutePath().normalize().equals(real.toAbsolutePath().normalize()));
        assertTrue(WorkspacePaths.sameDirectory(throughLink, real));
        assertTrue(WorkspacePaths.sameDirectory(real, throughLink));
    }

    @Test
    void aJunctionToAnotherDirectoryIsNotTheSameDirectory() throws IOException {
        assumeTrue(isWindows(), "junctions exist on Windows only");
        Path real = Files.createDirectories(home.resolve("profile/projects/session-1"));
        Files.createDirectories(home.resolve("elsewhere/projects/session-1"));
        linkJunction(home.resolve("workspace"), home.resolve("elsewhere"));

        assertFalse(WorkspacePaths.sameDirectory(home.resolve("workspace/projects/session-1"), real));
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().startsWith("windows");
    }

    private static void linkJunction(Path link, Path target) throws IOException {
        Process builder;
        try {
            builder = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).start();
        } catch (IOException error) {
            assumeTrue(false, "cmd.exe is not available: " + error);
            return;
        }
        try {
            String output = new String(builder.getInputStream().readAllBytes());
            int exit = builder.waitFor();
            assumeTrue(exit == 0 && Files.isDirectory(link), "mklink failed: " + output);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            assumeTrue(false, "interrupted while creating the junction");
        }
    }
}
