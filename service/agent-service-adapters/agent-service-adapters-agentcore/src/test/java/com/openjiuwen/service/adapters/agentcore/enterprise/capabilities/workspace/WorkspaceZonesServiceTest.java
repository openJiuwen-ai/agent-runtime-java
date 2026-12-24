/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Verifies the port of the Python workspace service: the zone rules, the containment of every path, the
 * listing, the deletion rules and the preview.
 */
class WorkspaceZonesServiceTest {

    @TempDir
    Path profile;

    private WorkspaceService service;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(profile.resolve("agent/workspace/projects"));
        Files.createDirectories(profile.resolve("agent/workspace/uploads"));
        service = new WorkspaceService(profile);
    }

    // --- zones -----------------------------------------------------------------------------------

    @Test
    void relativePathsNormalizeAndAbsoluteOnesAreRefused() {
        assertThat(WorkspaceZones.normalizeRelativePath(null)).isEmpty();
        assertThat(WorkspaceZones.normalizeRelativePath("./agent/workspace/")).isEqualTo("agent/workspace");
        assertThat(WorkspaceZones.normalizeRelativePath("agent\\workspace")).isEqualTo("agent/workspace");

        assertThatThrownBy(() -> WorkspaceZones.normalizeRelativePath("../escape"))
                .hasMessage("path_traversal");
        assertThatThrownBy(() -> WorkspaceZones.normalizeRelativePath("/etc")).hasMessage("absolute_path");
        assertThatThrownBy(() -> WorkspaceZones.normalizeRelativePath("C:/tmp")).hasMessage("absolute_path");
    }

    @Test
    void theZoneRulesFollowTheLongestPrefixAndTheRoleFiles() {
        WorkspaceZones zones = new WorkspaceZones();

        assertThat(zones.classify("agent/workspace/projects/demo/file.txt").wireName()).isEqualTo(
                "session_workspace");
        assertThat(zones.classify("agent/workspace/AGENT.md").wireName()).isEqualTo("role_md");
        assertThat(zones.classify("agent/workspace/memory/notes").wireName()).isEqualTo("memory");
        assertThat(zones.classify("agent/workspace/todo/a/b").wireName()).isEqualTo("session_todo");
        assertThat(zones.classify("agent/sessions-java/session-1/metadata.json").wireName()).isEqualTo(
                "session_meta");
        // The chat uploads of a session are artifacts, the rest of the session directory is not.
        assertThat(zones.classify("agent/sessions-java/session-1/uploads/pic.png").wireName()).isEqualTo(
                "artifact");
        assertThat(zones.classify("unknown/file.bin").wireName()).isEqualTo("other");
        assertThat(zones.classify("").wireName()).isEqualTo("other");

        assertThat(zones.isDeletable("agent/workspace/projects/demo/file.txt")).isTrue();
        assertThat(zones.isDeletable("agent/sessions-java/session-1/uploads/pic.png")).isTrue();
        assertThat(zones.isDeletable("agent/sessions-java/session-1/metadata.json")).isFalse();
        assertThat(zones.isDeletable("agent/workspace/AGENT.md")).isFalse();
    }

    // --- listTree --------------------------------------------------------------------------------

    @Test
    void aDirectoryListsSortedWithZonesAndDeletability() throws IOException {
        Files.writeString(profile.resolve("agent/workspace/projects/demo.txt"), "demo");
        Files.createDirectories(profile.resolve("agent/workspace/projects/a-dir"));

        Map<String, Object> tree = service.listTree("agent/workspace/projects");
        List<Map<String, Object>> entries = typed(tree.get("entries"));

        assertThat(tree.get("relative_path")).isEqualTo("agent/workspace/projects");
        // Directories first, then files, each alphabetical.
        assertThat(entries.stream().map(entry -> entry.get("name"))).containsExactly("a-dir", "demo.txt");
        assertThat(entries.get(0)).containsEntry("is_dir", true)
                .containsEntry("size_bytes", null)
                .containsEntry("deletable", true)
                .containsEntry("relative_path", "agent/workspace/projects/a-dir");
        assertThat(entries.get(1)).containsEntry("is_dir", false)
                .containsEntry("deletable", true)
                .containsKey("mime_hint")
                .containsKey("mtime_ms");
    }

    @Test
    void aDirectoryThatWasNeverCreatedListsAsEmpty() {
        assertThat(service.listTree("agent/workspace/todo")).isEqualTo(Map.of("relative_path",
                "agent/workspace/todo", "entries", List.of()));
    }

    @Test
    void aPathThatLeavesTheProfileIsRefused() {
        assertThatThrownBy(() -> service.listTree("../outside")).isInstanceOfSatisfying(
                WorkspaceService.WorkspaceException.class,
                error -> assertThat(error.code()).isEqualTo("BAD_REQUEST"));
    }

    @Test
    void aSymbolicLinkOutOfTheProfileIsRefused() throws IOException {
        Files.createDirectories(profile.resolve("agent/workspace/uploads"));
        Path link = profile.resolve("agent/workspace/uploads/link");
        try {
            Files.createSymbolicLink(link, Path.of(System.getProperty("java.io.tmpdir")));
            assertThatThrownBy(() -> service.listTree("agent/workspace/uploads/link"))
                    .isInstanceOf(WorkspaceService.WorkspaceException.class);
        } catch (java.lang.UnsupportedOperationException | java.io.IOException unsupported) {
            // Windows without the symlink privilege: the containment check is covered elsewhere.
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks are not available here");
        }
    }

    // --- preview ---------------------------------------------------------------------------------

    @Test
    void aTextFileIsPreviewedAndCutAtTheLimit() throws IOException {
        Files.writeString(profile.resolve("agent/workspace/uploads/notes.txt"), "x".repeat(40),
                StandardCharsets.UTF_8);

        Map<String, Object> preview = service.previewFile("agent/workspace/uploads/notes.txt", 10L);

        assertThat(preview).containsEntry("truncated", true).containsEntry("content", "xxxxxxxxxx");
        assertThat(service.previewFile("agent/workspace/uploads/notes.txt", null)).containsEntry("truncated",
                false);
    }

    @Test
    void aBinaryFilePreviewsWithoutContent() throws IOException {
        Files.write(profile.resolve("agent/workspace/uploads/blob.bin"), new byte[] {0, 1, 2, 3});

        assertThat(service.previewFile("agent/workspace/uploads/blob.bin", null))
                .containsEntry("content", null);
    }

    @Test
    void aDirectoryIsRefusedAndAMissingFileAnswersNotFound() throws IOException {
        assertThatThrownBy(() -> service.previewFile("agent/workspace/uploads", null))
                .isInstanceOfSatisfying(WorkspaceService.WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("BAD_REQUEST"));
        assertThatThrownBy(() -> service.previewFile("agent/workspace/uploads/missing.txt", null))
                .isInstanceOfSatisfying(WorkspaceService.WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
        assertThatThrownBy(() -> service.previewFile(null, null))
                .isInstanceOfSatisfying(WorkspaceService.WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("BAD_REQUEST"));
    }

    // --- delete ----------------------------------------------------------------------------------

    @Test
    void onlyDeletableZonesAreDeletedAndResultsArePerPath() throws IOException {
        Path file = profile.resolve("agent/workspace/projects/demo.txt");
        Files.writeString(file, "demo");
        Files.writeString(profile.resolve("agent/workspace/AGENT.md"), "keep");

        Map<String, Object> result = service.deleteEntries(List.of("agent/workspace/projects/demo.txt",
                "agent/workspace/AGENT.md", "agent/workspace/projects/missing.txt"));

        List<Map<String, Object>> results = (List<Map<String, Object>>) (Object) result.get("results");
        assertThat(results.get(0)).containsEntry("ok", true).containsEntry("error", null).containsEntry(
                "freed_bytes", 4L);
        assertThat(results.get(1)).containsEntry("ok", false).containsEntry("error", "forbidden_zone")
                .doesNotContainKey("freed_bytes");
        assertThat(results.get(2)).containsEntry("ok", false).containsEntry("error", "not_found");
        assertThat(file).doesNotExist();
        assertThat(profile.resolve("agent/workspace/AGENT.md")).exists();
    }

    @Test
    void aSymbolicLinkIsRemovedWithoutTouchingItsTarget() throws IOException {
        Files.createDirectories(profile.resolve("agent/workspace/uploads"));
        Path target = Files.createFile(profile.resolve("outside-target.txt"));
        Path link = profile.resolve("agent/workspace/uploads/link.txt");
        try {
            Files.createSymbolicLink(link, target);
        } catch (java.lang.UnsupportedOperationException | java.io.IOException unsupported) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks are not available here");
        }

        Map<String, Object> result = service.deleteEntries(List.of("agent/workspace/uploads/link.txt"));

        List<Map<String, Object>> linkResults = typed(result.get("results"));
        assertThat(linkResults.get(0)).containsEntry("ok", true).containsEntry("freed_bytes", 0L);
        assertThat(link).doesNotExist();
        assertThat(target).exists();
    }

    @Test
    void aDeletionBeyondItsBudgetIsRefused() throws IOException {
        Path directory = profile.resolve("agent/workspace/uploads/bulk");
        Files.createDirectories(directory);
        for (int index = 0; index < 4; index++) {
            Files.writeString(directory.resolve("f" + index + ".txt"), "x");
        }
        WorkspaceService small = new WorkspaceService(profile, new WorkspaceZones(), 32, 2,
                WorkspaceService.DEFAULT_MAX_DOWNLOAD_BYTES);

        Map<String, Object> result = small.deleteEntries(List.of("agent/workspace/uploads/bulk"));

        List<Map<String, Object>> bulkResults = typed(result.get("results"));
        assertThat(bulkResults.get(0)).containsEntry("ok", false).containsEntry("error", "delete_too_many");
        assertThat(directory.resolve("f0.txt")).exists();
    }

    // --- download and usage ----------------------------------------------------------------------

    @Test
    void aFileDownloadsAsItIsAndADirectoryAsAZipArchive() throws IOException {
        Path file = profile.resolve("agent/workspace/uploads/pic.txt");
        Files.writeString(file, "picture");

        WorkspaceService.Download download = service.downloadPayload("agent/workspace/uploads/pic.txt");
        assertThat(download.filename()).isEqualTo("pic.txt");
        assertThat(download.contentType()).isEqualTo("text/plain");
        assertThat(new String(download.content(), StandardCharsets.UTF_8)).isEqualTo("picture");

        WorkspaceService.Download zip = service.downloadPayload("agent/workspace/uploads");
        assertThat(zip.filename()).isEqualTo("uploads.zip");
        assertThat(zip.contentType()).isEqualTo("application/zip");
        assertThat(zip.content().length).isPositive();
    }

    @Test
    void aDownloadAboveItsLimitIsRefused() throws IOException {
        Path file = profile.resolve("agent/workspace/uploads/big.txt");
        Files.writeString(file, "123456");
        WorkspaceService small = new WorkspaceService(profile, new WorkspaceZones(), 32, 5000, 4);

        assertThatThrownBy(() -> small.downloadPayload("agent/workspace/uploads/big.txt"))
                .isInstanceOfSatisfying(WorkspaceService.WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("BAD_REQUEST"));
    }

    @Test
    void theProfileIsMeasuredBySummingItsFiles() throws IOException {
        Files.writeString(profile.resolve("agent/workspace/projects/demo.txt"), "12345");

        assertThat(service.measureUsedBytes()).isEqualTo(5);
        assertThat(new WorkspaceService(profile.resolve("agent/unknown")).measureUsedBytes()).isZero();
    }

    @SuppressWarnings("unchecked")
    private static <T> T typed(Object value) {
        return (T) value;
    }
}
