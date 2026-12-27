/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * First-party deterministic and workspace-confined file tools.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 *
 * @since 2026-12-21
 */
public final class WorkspaceToolProvider implements HarnessToolProvider {
    @Override
    public String id() {
        return "harness.workspace";
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        WorkspaceFiles files = new WorkspaceFiles(context.workspaceRoot());
        return List.of(
                function("echo", "Return the supplied text unchanged. Use this deterministic tool for diagnostics.",
                        schema(Map.of("text", stringProperty("Text to return verbatim")), List.of("text")),
                        input -> Map.of("success", true, "data", text(input.get("text")))),
                function("list_files", "List direct children of a directory inside the active workspace.",
                        schema(Map.of("path", stringProperty("Workspace-relative directory; use . for the root")),
                                List.of("path")),
                        input -> files.list(text(input.get("path")))),
                function("read_file", "Read one UTF-8 text file inside the active workspace (maximum 1 MiB).",
                        schema(Map.of("path", stringProperty("Workspace-relative file path")), List.of("path")),
                        input -> files.read(text(input.get("path")))),
                function("write_file", "Atomically write one UTF-8 text file inside the active workspace.",
                        schema(writeProperties(), List.of("path", "content")),
                        input -> files.write(text(input.get("path")), text(input.get("content")),
                                Boolean.TRUE.equals(input.get("overwrite")))),
                editFunction(files));
    }

    private static Tool editFunction(WorkspaceFiles files) {
        ToolCard card = ToolCard.builder().id("harness.workspace.edit_file").name("edit_file")
                .description("Replace exact text in a workspace-relative file. Ambiguous matches are rejected "
                                + "unless replace_all=true. Use old_string and new_string, not old_text/new_text.")
                .inputParams(schema(Map.of("path", stringProperty("Workspace-relative file path"),
                                "old_string", stringProperty("Exact non-empty text to replace"),
                                "new_string", stringProperty("Replacement text, possibly empty"),
                                "replace_all", Map.of("type", "boolean")),
                                List.of("path", "old_string", "new_string"))).build();
        return new Tool(card) {
            @Override
            protected Object invokeInternal(Map<String, Object> input, Map<String, Object> kwargs) {
                Map<String, Object> arguments = input == null ? Map.of() : input;
                return files.edit(stringArgument(arguments, "path"), stringArgument(arguments, "old_string"),
                        stringArgument(arguments, "new_string"), Boolean.TRUE.equals(arguments.get("replace_all")));
            }
        };
    }

    private static String stringArgument(Map<String, Object> input, String name) {
        return input.get(name) instanceof String value ? value : null;
    }

    private static LocalFunction function(String name, String description, Map<String, Object> schema,
            Function<Map<String, Object>, Object> function) {
        ToolCard card = ToolCard.builder().id("harness.workspace." + name).name(name)
                .description(description).inputParams(schema).build();
        return new LocalFunction(card, function);
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> writeProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("path", stringProperty("Workspace-relative file path"));
        properties.put("content", stringProperty("UTF-8 text content"));
        properties.put("overwrite", Map.of("type", "boolean", "description", "Replace an existing file"));
        return properties;
    }

    private static Map<String, Object> stringProperty(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
