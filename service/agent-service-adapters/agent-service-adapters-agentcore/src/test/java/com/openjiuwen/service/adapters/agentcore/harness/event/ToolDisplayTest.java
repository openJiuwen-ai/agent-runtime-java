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
 * Unit tests for the tool display formatter and the call-goal argument helpers.
 */
class ToolDisplayTest {

    @Test
    void displayNamesSummarizeTheFileQueryOrCommandArgument() {
        assertEquals("写入 a.java", ToolDisplay.buildToolDisplayName("write_file", map("path", "src/a.java")));
        assertEquals("读取 README.md", ToolDisplay.buildToolDisplayName("read_file", map("path", "README.md")));
        assertEquals("联网搜索 \"java 17\"", ToolDisplay.buildToolDisplayName("web_free_search", map("query", "java 17")));
        assertEquals("执行 npm test", ToolDisplay.buildToolDisplayName("bash", map("command", "npm test")));
        assertEquals("打包技能 my-skill", ToolDisplay.buildToolDisplayName("package_skill",
                map("skill_dir", "skill-drafts/my-skill")));
        assertEquals("", ToolDisplay.buildToolDisplayName("not-a-known-tool", map("path", "x")));
        assertEquals("", ToolDisplay.buildToolDisplayName(null, map()));
    }

    @Test
    void callGoalIsIgnoredWhenBuildingTheDisplayName() {
        assertEquals("写入 a.java", ToolDisplay.buildToolDisplayName("write_file",
                map("path", "src/a.java", "call_goal", "fix the bug")));
    }

    @Test
    void extractCallGoalRemovesTheGoalAndKeepsTheArgumentStyle() {
        Map<String, Object> arguments = map("path", "src/a.java", "call_goal", "fix bug");
        ToolDisplay.ExtractResult result = ToolDisplay.extractCallGoal(arguments);
        assertEquals("fix bug", result.name());
        assertEquals(map("path", "src/a.java"), result.cleaned());
        assertTrue(result.cleaned() instanceof Map);

        ToolDisplay.ExtractResult fromJson = ToolDisplay.extractCallGoal("{\"path\":\"x\",\"call_goal\":\"g\"}");
        assertEquals("g", fromJson.name());
        assertEquals("{\"path\":\"x\"}", fromJson.cleaned());
    }

    @Test
    void extractCallGoalWithoutGoalReturnsTheOriginalArguments() {
        Map<String, Object> arguments = map("path", "x");
        assertEquals(arguments, ToolDisplay.extractCallGoal(arguments).cleaned());
        assertEquals("", ToolDisplay.extractCallGoal(arguments).name());
    }

    @Test
    void injectCallGoalSchemaAddsAnOptionalStringProperty() {
        Map<String, Object> parameters = map("type", "object", "properties", new LinkedHashMap<String, Object>());
        ToolDisplay.injectCallGoalSchema(parameters);
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) parameters.get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> goal = (Map<String, Object>) properties.get("call_goal");
        assertEquals("string", goal.get("type"));
        assertEquals(null, parameters.get("required"));
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }
}
