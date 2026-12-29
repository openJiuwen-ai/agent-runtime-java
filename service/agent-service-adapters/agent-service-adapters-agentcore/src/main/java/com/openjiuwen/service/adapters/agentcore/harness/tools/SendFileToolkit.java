/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Validates project artifacts for delivery through the request's tool-result stream.
 * The server adds session-scoped download URLs, emits chat.file and persists that event.
 * This toolkit does not claim that an out-of-band push succeeded.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/harness/common/tools}
 * package, where it also carries a legacy multi-argument constructor and a String-returning entry point for
 * the team and code runtimes. Only the model-visible tool is kept.
 *
 * @since 2026-12-21
 */
public final class SendFileToolkit {
    /** Largest file one delivery may contain. */
    public static final long MAX_FILE_BYTES = 4L * 1024 * 1024;

    private final Path workspace;
    private final String channelId;

    /**
     * Create a toolkit bound to one project directory.
     *
     * @param workspace the project directory the toolkit is bound to
     */
    public SendFileToolkit(Path workspace) {
        this(workspace, "web");
    }

    private SendFileToolkit(Path workspace, String channelId) {
        this.workspace = workspace == null ? null : workspace.toAbsolutePath().normalize();
        this.channelId = channelId;
    }

    /**
     * Validate the entire batch before publishing any file; no partial or empty success.
     *
     * @param paths the paths of the files that are delivered
     * @param targetChannels the channels the files are delivered to
     * @return the result of the delivery, either the published files or one failure for the whole batch
     */
    public Map<String, Object> prepareFiles(Object paths, Object targetChannels) {
        if (Thread.currentThread().isInterrupted()) {
            return failure("CANCELLED", "File delivery was cancelled.");
        }
        if (!"web".equals(channelId) || !webOnly(targetChannels)) {
            return failure("UNSUPPORTED_CHANNEL", "File delivery currently supports the WebUI channel only.");
        }
        if (workspace == null) {
            return failure("WORKSPACE_REQUIRED", "File delivery requires the current session project directory.");
        }
        try {
            List<String> requested = paths(paths);
            if (requested.isEmpty() || requested.size() > 16) {
                return failure("INVALID_ARGUMENT", "Provide between 1 and 16 file paths.");
            }
            List<Map<String, Object>> files = new ArrayList<>();
            for (String raw : requested.stream().distinct().toList()) {
                Path file = validate(raw);
                long size = Files.size(file);
                if (size > MAX_FILE_BYTES) {
                    return failure("FILE_TOO_LARGE", "Each delivered file must be at most 4 MiB.");
                }
                String mime = Files.probeContentType(file);
                Map<String, Object> descriptor = new LinkedHashMap<>();
                descriptor.put("name", file.getFileName().toString());
                descriptor.put("path", file.toString());
                descriptor.put("size", size);
                descriptor.put("mime_type", mime == null ? "application/octet-stream" : mime);
                files.add(descriptor);
            }
            return Map.of("success", true, "files", files, "status", "prepared",
                    "message", "Files prepared for the current WebUI conversation.");
        } catch (IllegalArgumentException | SecurityException error) {
            return failure("FORBIDDEN_PATH", "Use regular, non-sensitive files inside the current project.");
        } catch (IOException error) {
            return failure("FILE_UNAVAILABLE", "The file does not exist or cannot be read.");
        }
    }

    /**
     * Build the model-visible delivery tool.
     *
     * @return the model-visible delivery tool
     */
    public List<Tool> getTools() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("abs_file_path_list", Map.of("type", "string", "description",
                "Absolute file path, or a JSON-encoded array of absolute file paths in the current project."));
        properties.put("target_channels", Map.of("type", "array", "items", Map.of("type", "string"),
                "description", "Omit to deliver to this WebUI conversation. Only web is supported."));
        ToolCard card = ToolCard.builder().id("harness.files.send").name("send_file_to_user")
                .description("Deliver existing project files as downloadable attachments in the current WebUI chat. "
                        + "Maximum 16 files, 4 MiB each. Does not send files to other users or external channels.")
                .inputParams(Map.of("type", "object", "properties", properties,
                        "required", List.of("abs_file_path_list"), "additionalProperties", false)).build();
        return List.of(new LocalFunction(card,
                args -> prepareFiles(args.get("abs_file_path_list"), args.get("target_channels"))));
    }

    private Path validate(String raw) throws IOException {
        Path path = Path.of(raw);
        if (!path.isAbsolute() || !path.normalize().startsWith(workspace)) {
            throw new SecurityException("unbound file");
        }
        for (Path part : path) {
            String name = part.toString().toLowerCase(Locale.ROOT);
            if (isPrivateFileName(name)) {
                throw new SecurityException("private file");
            }
        }
        // Only what lies inside the project counts: the way to it is trusted and may lead through a link, because the
        // gateway replaces <data>/workspace and <data>/agent by links when it first starts.
        for (Path current = path.normalize(); !current.equals(workspace); current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new SecurityException("symbolic link");
            }
        }
        Path real = path.toRealPath();
        if (!real.startsWith(workspace.toRealPath()) || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecurityException("not a project file");
        }
        return real;
    }

    private static boolean isPrivateFileName(String name) {
        return "..".equals(name) || ".git".equals(name) || name.startsWith(".env") || ".ssh".equals(name)
                || name.endsWith(".pem") || name.endsWith(".key") || "apiconfig.json".equals(name);
    }

    private static List<String> paths(Object input) throws IOException {
        Object value = input;
        if (value instanceof String text) {
            value = text.strip().startsWith("[") ? HarnessJson.MAPPER.readValue(text, List.class) : List.of(text);
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("expected file paths");
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String path) || path.isBlank()) {
                throw new IllegalArgumentException("expected a nonempty path");
            }
            result.add(path);
        }
        return result;
    }

    private static boolean webOnly(Object channels) {
        return channels == null || channels instanceof List<?> list
                && list.stream().allMatch("web"::equals);
    }

    private static Map<String, Object> failure(String code, String message) {
        return Map.of("success", false, "error", Map.of("code", code, "message", message));
    }
}
