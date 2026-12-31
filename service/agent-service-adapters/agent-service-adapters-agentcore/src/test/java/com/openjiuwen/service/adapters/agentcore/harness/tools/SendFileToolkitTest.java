/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the project-bound file delivery toolkit.
 */
class SendFileToolkitTest {
    @TempDir
    Path root;

    private SendFileToolkit toolkit;

    @BeforeEach
    void setUp() {
        toolkit = new SendFileToolkit(root);
    }

    @Test
    void preparesExistingProjectFilesWithMimeTypes() throws IOException {
        Path file = root.resolve("report.txt");
        Files.writeString(file, "hello");
        Map<String, Object> result = toolkit.prepareFiles(List.of(file.toString()), null);
        assertEquals(true, result.get("success"));
        assertEquals("prepared", result.get("status"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) result.get("files");
        assertEquals(1, files.size());
        assertEquals("report.txt", files.get(0).get("name"));
        assertEquals(5L, files.get(0).get("size"));
        assertTrue(String.valueOf(files.get(0).get("mime_type")).startsWith("text/"));
    }

    @Test
    void acceptsAJsonEncodedPathArray() throws IOException {
        Path file = root.resolve("a.txt");
        Files.writeString(file, "x");
        String encoded = HarnessJson.stringify(List.of(file.toString()));
        assertEquals(true, toolkit.prepareFiles(encoded, null).get("success"));
    }

    @Test
    void rejectsPathsOutsideTheProjectAndRelativePaths() throws IOException {
        Path outside = Files.createTempDirectory("outside");
        Path file = outside.resolve("x.txt");
        Files.writeString(file, "x");
        assertEquals("FORBIDDEN_PATH", error(toolkit.prepareFiles(List.of(file.toString()), null)).get("code"));
        assertEquals("FORBIDDEN_PATH", error(toolkit.prepareFiles(List.of("relative.txt"), null)).get("code"));
    }

    /**
     * The gateway replaces {@code <data>/workspace} by a link to {@code <data>/profile}.
     *
     * @throws IOException when the files of the project cannot be created
     */
    @Test
    void acceptsAProjectThatIsReachedThroughALink() throws IOException {
        Path project = Files.createDirectories(root.resolve("profile/projects/p"));
        Files.writeString(project.resolve("made.skill"), "x");
        Path linked = link(root.resolve("workspace"), root.resolve("profile")).resolve("projects/p");

        SendFileToolkit linkedToolkit = new SendFileToolkit(linked);

        for (String path : List.of("made.skill", "./made.skill")) {
            assertEquals(true, linkedToolkit.prepareFiles(List.of(linked + "/" + path), null).get("success"), path);
        }
    }

    @Test
    void rejectsLinksInsideTheProject() throws IOException {
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "x");
        Path project = Files.createDirectories(root.resolve("project"));
        SendFileToolkit projectToolkit = new SendFileToolkit(project);
        Path linkedFile = link(project.resolve("file.txt"), outside.resolve("secret.txt"));
        Path linkedDirectory = link(project.resolve("dir"), outside);

        for (Path path : List.of(linkedFile, linkedDirectory.resolve("secret.txt"))) {
            assertEquals("FORBIDDEN_PATH", error(projectToolkit.prepareFiles(List.of(path.toString()), null))
                    .get("code"), path.toString());
        }
    }

    private static Path link(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            return Assumptions.abort("symbolic links are not available here");
        }
    }

    @Test
    void rejectsSensitiveFileNamesAnywhereInThePath() {
        for (String name : List.of(".env", ".env.local", "id_rsa.pem", "server.key", ".ssh/config",
                ".git/config", "apiconfig.json", "..")) {
            Path file = root.resolve(name);
            assertEquals("FORBIDDEN_PATH", error(toolkit.prepareFiles(List.of(file.toString()), null)).get("code"),
                    name);
        }
    }

    @Test
    void rejectsMissingFilesAndOversizedFiles() throws IOException {
        assertEquals("FILE_UNAVAILABLE", error(toolkit.prepareFiles(
                List.of(root.resolve("missing.txt").toString()), null)).get("code"));
        Path big = root.resolve("big.bin");
        Files.write(big, new byte[(int) SendFileToolkit.MAX_FILE_BYTES + 1]);
        assertEquals("FILE_TOO_LARGE", error(toolkit.prepareFiles(List.of(big.toString()), null)).get("code"));
    }

    @Test
    void batchValidationIsAtomic() throws IOException {
        Path good = root.resolve("good.txt");
        Files.writeString(good, "g");
        assertEquals("FILE_UNAVAILABLE", error(toolkit.prepareFiles(
                List.of(good.toString(), root.resolve("missing.txt").toString()), null)).get("code"));
    }

    @Test
    void rejectsEmptyBatchesAndUnsupportedChannels() {
        assertEquals("INVALID_ARGUMENT", error(toolkit.prepareFiles(List.of(), null)).get("code"));
        // A bare string is treated as one path, and a relative path is forbidden like any other unbound path.
        assertEquals("FORBIDDEN_PATH", error(toolkit.prepareFiles("not-a-list", null)).get("code"));
        assertEquals("UNSUPPORTED_CHANNEL", error(toolkit.prepareFiles(List.of("x"), List.of("slack"))).get("code"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> result) {
        assertEquals(false, result.get("success"));
        return (Map<String, Object>) result.get("error");
    }
}
