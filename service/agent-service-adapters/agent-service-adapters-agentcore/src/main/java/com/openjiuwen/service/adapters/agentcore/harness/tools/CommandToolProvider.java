/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.service.adapters.agentcore.harness.event.SensitiveDataFilter;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Adapts the command runtime to confined, lifecycle-owned harness tools.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 *
 * @since 2026-12-21
 */
public final class CommandToolProvider implements HarnessToolProvider {
    @Override
    public String id() {
        return "harness.command";
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        ManagedCommandRuntime runtime = context.commandRuntime();
        if (runtime == null) {
            return List.of();
        }
        Path workspaceRoot = context.workspaceRoot().toAbsolutePath().normalize();
        if (!WorkspacePaths.sameDirectory(runtime.workspaceRoot(), workspaceRoot)) {
            throw new IllegalArgumentException("command runtime workspace " + runtime.workspaceRoot()
                    + " does not match tool workspace " + workspaceRoot);
        }
        return List.of(
                ToolSupport.contextFunction("harness.command.bash", "bash",
                        "Run a shell command in the current session project directory. Commands are sandboxed; "
                                + "sudo and system-level installation are always disabled. Use background=true "
                                + "for a service, then process_status/process_stop with its opaque handle.",
                        ToolSupport.schema(bashProperties(), List.of("command")),
                        (input, kwargs) -> execute(runtime, ToolSupport.sessionId(kwargs), input)),
                ToolSupport.contextFunction("harness.command.status", "process_status",
                        "Inspect a background process owned by this Agent runtime.",
                        ToolSupport.schema(Map.of("handle_id",
                                ToolSupport.stringProperty("Opaque handle returned by bash background mode")),
                                List.of("handle_id")),
                        (input, kwargs) -> operation(() -> runtime.status(ToolSupport.sessionId(kwargs),
                                ToolSupport.text(input.get("handle_id"))))),
                ToolSupport.contextFunction("harness.command.stop", "process_stop",
                        "Stop a background process and all descendant processes owned by this Agent runtime.",
                        ToolSupport.schema(Map.of("handle_id",
                                ToolSupport.stringProperty("Opaque handle returned by bash background mode")),
                                List.of("handle_id")),
                        (input, kwargs) -> operation(() -> runtime.stop(ToolSupport.sessionId(kwargs),
                                ToolSupport.text(input.get("handle_id"))))));
    }

    private static Map<String, Object> execute(ManagedCommandRuntime runtime, String sessionId,
            Map<String, Object> input) {
        return operation(() -> {
            String command = ToolSupport.text(input.get("command"));
            int outputLimit = ToolSupport.integer(input.get("max_output_chars"),
                    ManagedCommandRuntime.DEFAULT_OUTPUT_LIMIT, 1_024, ManagedCommandRuntime.MAX_OUTPUT_LIMIT);
            List<String> writablePaths = strings(input.get("writable_paths"));
            if (Boolean.TRUE.equals(input.get("background"))) {
                return runtime.start(sessionId, command, outputLimit, writablePaths);
            }
            int timeoutSeconds = ToolSupport.integer(input.get("timeout_seconds"),
                    (int) ManagedCommandRuntime.DEFAULT_TIMEOUT.toSeconds(), 1, 1_800);
            return runtime.execute(sessionId, command, Duration.ofSeconds(timeoutSeconds), outputLimit,
                    writablePaths);
        });
    }

    private static Map<String, Object> operation(CommandOperation operation) {
        try {
            ManagedCommandRuntime.CommandResult result = operation.run();
            boolean isSuccess = "running".equals(result.state())
                    || ("exited".equals(result.state()) && Integer.valueOf(0).equals(result.exitCode()));
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("success", isSuccess);
            response.put("data", result.toMap());
            if (!isSuccess && "exited".equals(result.state())
                    && result.stderr().contains("not a git repository")) {
                response.put("error", Map.of("code", "GIT_NOT_INITIALIZED", "message",
                        "The command directory is not a Git repository. Files and tests can still be used. "
                        + "Inspect the selected project; initialize Git only with user authorization. "
                        + "Do not search ancestor directories or hide the failing exit code."));
            }
            return response;
        } catch (IllegalArgumentException error) {
            return ToolSupport.failure("COMMAND_REJECTED", safeMessage(error));
        } catch (IllegalStateException error) {
            return ToolSupport.failure("COMMAND_UNAVAILABLE", safeMessage(error));
        }
    }

    private static Map<String, Object> bashProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("command", ToolSupport.stringProperty("Shell command to run from the session project root"));
        properties.put("timeout_seconds", ToolSupport.integerProperty(
                "Foreground timeout in seconds; ignored for background services", 1, 1_800));
        properties.put("max_output_chars", ToolSupport.integerProperty(
                "Combined per-stream capture limit", 1_024, ManagedCommandRuntime.MAX_OUTPUT_LIMIT));
        properties.put("background", Map.of("type", "boolean",
                "description", "Start as an owned background service and return an opaque handle"));
        properties.put("writable_paths", Map.of("type", "array", "maxItems", 8,
                "items", Map.of("type", "string"),
                "description", "Existing absolute paths outside the project requiring separate approval"));
        return properties;
    }

    private static List<String> strings(Object value) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("writable_paths must be an array");
        }
        return list.stream().map(String::valueOf).toList();
    }

    private static String safeMessage(RuntimeException error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? "command operation failed"
                : SensitiveDataFilter.sanitize(message);
    }

    @FunctionalInterface
    private interface CommandOperation {
        /**
         * Runs one command tool operation on the runtime.
         *
         * @return the result of the operation, in the state {@code running} or {@code exited}
         */
        ManagedCommandRuntime.CommandResult run();
    }
}
