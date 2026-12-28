/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Packages a skill the agent drafted in its workspace, so that the user can save it.
 *
 * <p>The Python product packages with scripts that need a shell. This tool runs in the process instead, works on
 * every operating system and needs no approval, because it only writes one file next to the draft. It never installs
 * a skill: that is the user's decision.
 *
 * @since 2026-12-23
 */
public final class PackageSkillToolProvider implements HarnessToolProvider {
    private static final Logger log = LoggerFactory.getLogger(PackageSkillToolProvider.class);
    private static final String ARGUMENT = "skill_dir";
    private static final String NEXT_STEP = "Call send_file_to_user with this path as abs_file_path_list. Then tell "
            + "the user to click Save on the file card; the skill is installed only by that click.";

    @Override
    public String id() {
        return "harness.skill_package";
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        return List.of(ToolSupport.function("harness.skill.package", "package_skill",
                "Validate a drafted skill directory and package it as <name>.skill next to that directory. The "
                        + "directory must contain SKILL.md with a YAML front matter: name (lowercase letters, digits "
                        + "and single hyphens, at most 64 characters) and description (at most 1024 characters, no "
                        + "angle brackets). The package may have at most 4 MiB. Does not install the skill.",
                ToolSupport.schema(Map.of(ARGUMENT, ToolSupport.stringProperty(
                        "Workspace-relative directory that contains SKILL.md")), List.of(ARGUMENT)),
                input -> packageSkill(context.workspaceRoot(), input.get(ARGUMENT))));
    }

    private static Map<String, Object> packageSkill(Path workspace, Object argument) {
        if (!(argument instanceof String value) || value.isBlank()) {
            return ToolSupport.failure("INVALID_ARGUMENT", "skill_dir is required");
        }
        try {
            Path root = activeRoot(workspace);
            Path draft = draft(root, value.strip());
            Path file = SkillPackages.pack(draft, draft.getParent());
            String fileName = file.getFileName().toString();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("path", spelledLikeTheWorkspace(workspace, root, file).toString());
            result.put("name", fileName.substring(0, fileName.lastIndexOf('.')));
            result.put("size", Files.size(file));
            result.put("next_step", NEXT_STEP);
            return result;
        } catch (SkillPackageException error) {
            log.info("Skill draft not packaged: code={}", error.code());
            return ToolSupport.failure(error.code(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ToolSupport.failure("FORBIDDEN_PATH", error instanceof InvalidPathException
                    ? "skill_dir is not a valid path" : error.getMessage());
        } catch (IOException | SecurityException error) {
            // Mostly a mistyped path of the model, so no stack trace.
            log.info("Skill draft not packaged: reason={}", error.getClass().getSimpleName());
            return ToolSupport.failure("DIRECTORY_UNAVAILABLE", "skill_dir does not exist or cannot be read; use "
                    + "list_files to find the directory that contains SKILL.md");
        }
    }

    /**
     * Resolves the draft with the rules of the workspace file tools: relative, existing, no link out.
     *
     * @param root the workspace root the draft must stay below
     * @param value the value of {@code skill_dir} as the model gave it
     * @return the real path of the draft
     * @throws IOException when the draft cannot be resolved to an existing directory
     */
    private static Path draft(Path root, String value) throws IOException {
        Path relative = Path.of(value);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("absolute paths are not allowed; pass a workspace-relative directory");
        }
        Path lexical = root.resolve(relative).normalize();
        if (!lexical.startsWith(root)) {
            throw new IllegalArgumentException("skill_dir escapes the workspace");
        }
        Path real = lexical.toRealPath();
        if (!real.startsWith(root)) {
            throw new IllegalArgumentException("skill_dir escapes the workspace");
        }
        // The package is written next to the draft, and the workspace itself holds more than one skill.
        if (real.equals(root) || !Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("skill_dir must be a directory below the workspace root");
        }
        return real;
    }

    private static Path activeRoot(Path workspace) throws IOException {
        String tenantRoot = CwdContext.getTenantRoot();
        return (tenantRoot == null || tenantRoot.isBlank() ? workspace : Path.of(tenantRoot)).toRealPath();
    }

    /**
     * Names the package below the workspace as the tools were given it. {@code send_file_to_user} compares spellings,
     *       and a directory junction on the way makes the real path look foreign to it.
     *
     * @param workspace the workspace as the tools were given it
     * @param root the real path of the workspace
     * @param file the file that is named
     * @return the file below the workspace, spelled as the tools were given it
     */
    private static Path spelledLikeTheWorkspace(Path workspace, Path root, Path file) {
        return WorkspacePaths.sameDirectory(workspace, root) ? workspace.resolve(root.relativize(file)) : file;
    }
}
