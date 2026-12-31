/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.sysop.cwd.CwdContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for the path-confined workspace file operations.
 *
 * <p>Every test runs without a tenant root so that the workspace root passed to {@link WorkspaceFiles} is the
 * active root; one test binds a tenant root to prove it takes precedence.
 */
class WorkspaceFilesTest {
    @TempDir
    Path root;

    @TempDir
    Path outside;

    private WorkspaceFiles files;

    @BeforeEach
    void setUp() {
        CwdContext.reset();
        files = new WorkspaceFiles(root);
    }

    @AfterEach
    void tearDown() {
        CwdContext.reset();
    }

    @Test
    void writeThenReadRoundTripsUtf8Content() {
        assertEquals(true, files.write("notes/中文.txt", "你好，世界", false).get("success"));
        Map<String, Object> read = files.read("notes/中文.txt");
        assertEquals(true, read.get("success"));
        assertEquals("你好，世界", data(read).get("content"));
        assertEquals("notes/中文.txt", data(read).get("path"));
    }

    @Test
    void listReturnsSortedChildrenWithTypes() throws IOException {
        files.write("b.txt", "b", false);
        files.write("a.txt", "a", false);
        Files.createDirectories(root.resolve("dir"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> entries = (List<Map<String, Object>>) data(files.list(".")).get("entries");
        assertEquals(List.of("a.txt", "b.txt", "dir"), entries.stream().map(e -> e.get("path")).toList());
        assertEquals("directory", entries.get(2).get("type"));
        assertEquals("file", entries.get(0).get("type"));
        assertEquals(false, data(files.list(".")).get("truncated"));
    }

    @Test
    void absoluteAndEscapingPathsAreRejected() {
        assertEquals("FILE_READ_FAILED", error(files.read(outside.resolve("x.txt").toString())).get("code"));
        assertEquals("FILE_WRITE_FAILED", error(files.write("../escape.txt", "x", true)).get("code"));
        assertEquals("FILE_LIST_FAILED", error(files.list("../")).get("code"));
        assertFalse(Files.exists(root.getParent().resolve("escape.txt")));
    }

    @Test
    void existingFileIsNotOverwrittenWithoutFlag() {
        files.write("a.txt", "one", false);
        assertEquals("FILE_EXISTS", error(files.write("a.txt", "two", false)).get("code"));
        assertEquals("one", data(files.read("a.txt")).get("content"));
        assertEquals(true, files.write("a.txt", "two", true).get("success"));
        assertEquals("two", data(files.read("a.txt")).get("content"));
    }

    @Test
    void editRejectsAmbiguousMatchUnlessReplaceAll() {
        files.write("a.txt", "x y x", false);
        assertEquals("EDIT_AMBIGUOUS", error(files.edit("a.txt", "x", "z", false)).get("code"));
        assertEquals(true, files.edit("a.txt", "x", "z", true).get("success"));
        assertEquals("z y z", data(files.read("a.txt")).get("content"));
        assertEquals("EDIT_NOT_FOUND", error(files.edit("a.txt", "missing", "z", false)).get("code"));
        assertEquals("INVALID_EDIT_INPUT", error(files.edit("a.txt", "", "z", false)).get("code"));
    }

    @Test
    void symbolicLinkTargetsAreNotWritable() throws IOException {
        Files.createDirectories(outside);
        Path link = root.resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException unsupported) {
            // Without the privilege to create a symbolic link the guard cannot be exercised.
            assumeTrue(false, "symbolic links are not available");
        }
        assertEquals("FILE_WRITE_FAILED", error(files.write("link/file.txt", "x", true)).get("code"));
        assertFalse(Files.exists(outside.resolve("file.txt")));
    }

    @Test
    void boundTenantRootTakesPrecedenceOverWorkspaceRoot() throws IOException {
        Path tenant = root.resolve("tenant");
        Files.createDirectories(tenant);
        CwdContext.setTenantRoot(tenant.toString());
        files.write("only-in-tenant.txt", "t", false);
        assertTrue(Files.exists(tenant.resolve("only-in-tenant.txt")));
        assertEquals("only-in-tenant.txt", data(files.read("only-in-tenant.txt")).get("path"));
    }

    private static Map<String, Object> data(Map<String, Object> result) {
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        return data;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> result) {
        assertEquals(false, result.get("success"));
        return (Map<String, Object>) result.get("error");
    }
}
