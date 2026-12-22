/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the todo snapshot formatter the stream rail sends to the front end.
 */
class TodoSnapshotTest {

    @Test
    void itemsAreFormattedWithAFallbackActiveForm() {
        List<Map<String, Object>> todos = List.of(item("1", "write tests", "in_progress"), item("2", "ship", "pending"));
        List<Map<String, Object>> formatted = TodoSnapshot.formatTodosForFrontend(todos);
        assertEquals(2, formatted.size());
        assertEquals("write tests", formatted.get(0).get("content"));
        assertEquals("write tests", formatted.get(0).get("activeForm"));
        assertEquals("in_progress", formatted.get(0).get("status"));
    }

    @Test
    void activeFormIsKeptWhenPresent() {
        List<Map<String, Object>> formatted = TodoSnapshot.formatTodosForFrontend(
                List.of(item("1", "write tests", "pending", "Writing tests")));
        assertEquals("Writing tests", formatted.get(0).get("activeForm"));
    }

    @Test
    void emptyOrNullInputYieldsAnEmptyList() {
        assertTrue(TodoSnapshot.formatTodosForFrontend(null).isEmpty());
        assertTrue(TodoSnapshot.formatTodosForFrontend(List.of()).isEmpty());
        assertTrue(TodoSnapshot.formatTodosForFrontend(List.of("not-a-map")).isEmpty());
    }

    private static Map<String, Object> item(String id, String content, String status, String... activeForm) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("content", content);
        item.put("status", status);
        if (activeForm.length > 0) {
            item.put("activeForm", activeForm[0]);
        }
        return item;
    }
}
