/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the deterministic tool registry.
 */
class HarnessToolRegistryTest {

    @TempDir
    Path root;

    @Test
    void defaultsRegisterTheProvidersOfThisPhase() {
        // Providers are ordered by order() then id(); SendFileToolProvider and PackageSkillToolProvider keep the
        // default order of 100, so they are assembled last. Free search is enabled by default, so the search tool is
        // present.
        List<String> ids = HarnessToolRegistry.defaults().build(new HarnessToolContext(root, Map.of(), null))
                .stream().map(tool -> tool.getCard().getId()).toList();
        assertEquals(List.of("harness.workspace.echo", "harness.workspace.list_files",
                "harness.workspace.read_file", "harness.workspace.write_file", "harness.workspace.edit_file",
                "harness.web.fetch", "harness.web.search", "harness.todo.create", "harness.todo.list",
                "harness.todo.get", "harness.todo.modify", "harness.memory.search", "harness.memory.get",
                "harness.memory.write", "harness.memory.edit", "harness.memory.read", "harness.files.send",
                "harness.skill.package"), ids);
    }

    @Test
    void commandToolsAreLeftOutWithoutACommandRuntime() {
        List<Tool> tools = HarnessToolRegistry.defaults().build(new HarnessToolContext(root, Map.of(), null));
        assertTrue(tools.stream().noneMatch(tool -> tool.getCard().getName().equals("bash")));
        assertTrue(tools.stream().noneMatch(tool -> tool.getCard().getName().equals("process_status")));
    }

    @Test
    void searchToolIsOnlyRegisteredWhenFreeSearchIsEnabled() {
        assertTrue(names(Map.of("FREE_SEARCH_DDG_ENABLED", "false")).contains("web_fetch_webpage"));
        assertTrue(names(Map.of("FREE_SEARCH_DDG_ENABLED", "false")).stream()
                .noneMatch(name -> name.equals("web_free_search")));
        assertTrue(names(Map.of()).contains("web_free_search"));
    }

    @Test
    void duplicateProviderIdIsRejected() {
        HarnessToolRegistry registry = new HarnessToolRegistry().register(new WorkspaceToolProvider());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> registry.register(new WorkspaceToolProvider()));
        assertEquals("duplicate tool provider id: harness.workspace", error.getMessage());
    }

    @Test
    void providerWithoutIdIsRejected() {
        HarnessToolProvider nameless = new HarnessToolProvider() {
            @Override
            public String id() {
                return " ";
            }

            @Override
            public List<Tool> createTools(HarnessToolContext context) {
                return List.of();
            }
        };
        assertThrows(IllegalArgumentException.class, () -> new HarnessToolRegistry().register(nameless));
        assertThrows(IllegalArgumentException.class, () -> new HarnessToolRegistry().register(null));
    }

    private List<String> names(Map<String, String> environment) {
        return HarnessToolRegistry.defaults().build(new HarnessToolContext(root, environment, null))
                .stream().map(tool -> tool.getCard().getName()).toList();
    }
}
