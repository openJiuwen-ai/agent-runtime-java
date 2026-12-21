/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the workspace-confined memory tools.
 */
class MemoryToolProviderTest {

    @TempDir
    Path root;

    private Map<String, Tool> tools;

    @BeforeEach
    void setUp() {
        tools = new HarnessToolRegistry().register(new MemoryToolProvider())
                .build(new HarnessToolContext(root)).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));
    }

    @Test
    void writeReadAndAppendRoundTrip() {
        assertEquals(true, invoke("write_memory", Map.of("path", "notes.md", "content", "first")).get("success"));
        assertEquals(true, invoke("write_memory", Map.of("path", "notes.md", "content", " second",
                "append", true)).get("success"));
        Map<String, Object> read = invoke("read_memory", Map.of("path", "notes.md"));
        assertEquals("first second", data(read).get("content"));
        assertEquals(1, data(read).get("line_count"));
    }

    @Test
    void blankPathDefaultsToMemoryDotMd() {
        invoke("write_memory", Map.of("path", "", "content", "default"));
        assertEquals("MEMORY.md", data(invoke("read_memory", Map.of("path", ""))).get("path"));
    }

    @Test
    void escapingAndAbsolutePathsAreRejected() {
        assertEquals("MEMORY_WRITE_FAILED", error(invoke("write_memory", Map.of("path", "../x.md", "content", "x")))
                .get("code"));
        assertEquals("MEMORY_READ_FAILED", error(invoke("read_memory", Map.of("path", "C:/x.md"))).get("code"));
        assertFalse(Files.exists(root.getParent().resolve("x.md")));
    }

    @Test
    void editRequiresAUniqueMatch() {
        invoke("write_memory", Map.of("path", "m.md", "content", "a b a"));
        assertEquals("MEMORY_EDIT_AMBIGUOUS", error(invoke("edit_memory",
                Map.of("path", "m.md", "old_text", "a", "new_text", "z"))).get("code"));
        assertEquals("MEMORY_EDIT_FAILED", error(invoke("edit_memory",
                Map.of("path", "m.md", "old_text", "", "new_text", "z"))).get("code"));
        assertEquals(true, invoke("edit_memory", Map.of("path", "m.md", "old_text", "b", "new_text", "z"))
                .get("success"));
        assertEquals("a z a", data(invoke("read_memory", Map.of("path", "m.md"))).get("content"));
    }

    @Test
    void searchReportsLineNumbersAndSnippets() {
        invoke("write_memory", Map.of("path", "a.md", "content", "alpha\nbeta\nalpha"));
        invoke("write_memory", Map.of("path", "b.md", "content", "gamma"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matches = (List<Map<String, Object>>) data(invoke("memory_search",
                Map.of("query", "alpha"))).get("matches");
        assertEquals(2, matches.size());
        assertEquals("a.md", matches.get(0).get("path"));
        assertEquals(0, matches.get(0).get("line"));
        assertEquals(2, matches.get(1).get("line"));
        assertEquals(true, data(invoke("memory_search", Map.of("query", "alpha", "max_results", 1)))
                .get("truncated"));
        // Only a strictly empty query is rejected; the private repository does not trim blank queries.
        assertEquals("MEMORY_SEARCH_FAILED", error(invoke("memory_search", Map.of("query", ""))).get("code"));
    }

    private Map<String, Object> invoke(String name, Map<String, Object> input) {
        try {
            return cast(tools.get(name).invoke(input, Map.of()));
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static Map<String, Object> data(Map<String, Object> result) {
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        return data;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> result) {
        assertFalse((Boolean) result.get("success"));
        return (Map<String, Object>) result.get("error");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
