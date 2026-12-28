/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.server.skill.FileTrees;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The skills a package brings. While the package is connected they are copied to
 * {@code <mcp directory>/skills/<package>/<skill>}, where the Python kernel keeps them, too.
 *
 * @since 2026-12-28
 */
final class McpPackageSkills {
    private static final Logger log = LoggerFactory.getLogger(McpPackageSkills.class);

    private static final String DIRECTORY = "skills";
    private static final String SKILL_FILE = "SKILL.md";

    private McpPackageSkills() {
    }

    /**
     * Returns the directory with the copied skills of a package.
     *
     * @param mcpDirectory MCP directory of the user
     * @param name package id
     * @return the directory, existing or not
     */
    static Path directoryOf(Path mcpDirectory, String name) {
        return mcpDirectory.resolve(DIRECTORY).resolve(name);
    }

    /**
     * Copies the skills of a package and replaces those of an earlier version. A skill that cannot be copied is logged
     * and left out as a whole.
     *
     * @param mcpDirectory MCP directory of the user
     * @param item the package
     * @return names of the copied skills
     */
    static List<String> install(Path mcpDirectory, McpPackage item) {
        List<String> installed = new ArrayList<>();
        Path root = directoryOf(mcpDirectory, item.id());
        try {
            FileTrees.delete(root);
            Map<String, Path> skills = skillsOf(item);
            if (skills.isEmpty()) {
                return installed;
            }
            if (!Files.isDirectory(mcpDirectory)) {
                Files.createDirectories(mcpDirectory);
            }
            Files.createDirectories(root);
            for (Map.Entry<String, Path> skill : skills.entrySet()) {
                if (copy(skill.getValue(), root.resolve(skill.getKey()), item.id())) {
                    installed.add(skill.getKey());
                }
            }
        } catch (IOException e) {
            log.warn("Skills of a connector package cannot be installed, package={}", item.id(), e);
        }
        return installed;
    }

    /**
     * Deletes the copied skills of a package.
     *
     * @param mcpDirectory MCP directory of the user
     * @param name package id
     * @return false when some of them are still there
     */
    static boolean remove(Path mcpDirectory, String name) {
        try {
            FileTrees.delete(directoryOf(mcpDirectory, name));
            return true;
        } catch (IOException e) {
            log.warn("Skills of a connector package cannot be deleted, package={}", name, e);
            return false;
        }
    }

    /**
     * A declared directory is one skill, named like the package, or holds one skill per directory.
     *
     * @param item the package
     * @return source directory by skill name
     * @throws IOException when a declared directory cannot be listed
     */
    private static Map<String, Path> skillsOf(McpPackage item) throws IOException {
        Map<String, Path> skills = new LinkedHashMap<>();
        for (Path declared : item.skillDirectories()) {
            if (Files.isRegularFile(declared.resolve(SKILL_FILE))) {
                skills.put(item.id(), declared);
            } else {
                try (Stream<Path> entries = Files.list(declared)) {
                    entries.filter(entry -> Files.isRegularFile(entry.resolve(SKILL_FILE))).sorted()
                            .forEach(entry -> skills.put(entry.getFileName().toString(), entry));
                }
            }
        }
        return skills;
    }

    private static boolean copy(Path source, Path target, String name) throws IOException {
        try {
            FileTrees.copy(source, target);
            List<Path> documents;
            try (Stream<Path> files = Files.walk(target)) {
                documents = files.filter(file -> file.toString().endsWith(".md") && Files.isRegularFile(file)).toList();
            }
            for (Path document : documents) {
                insertPath(document, name, target);
            }
            return true;
        } catch (IOException e) {
            log.warn("Skill of a connector package left out, package={} skill={}", name, target.getFileName(), e);
            FileTrees.delete(target);
            return false;
        }
    }

    /**
     * Replaces {@code @skills/connector-<package>} by the directory of the skill: the shell the commands of the skill
     * run in does not know the placeholder. References to other packages stay.
     *
     * @param document Markdown file of the copied skill
     * @param name package id
     * @param directory directory of the copied skill
     * @throws IOException when the document cannot be read or written
     */
    private static void insertPath(Path document, String name, Path directory) throws IOException {
        String text;
        try {
            text = Files.readString(document, StandardCharsets.UTF_8);
        } catch (CharacterCodingException e) {
            log.debug("Document is not UTF-8 and stays as it is, package={}", name);
            return;
        }
        // The name may be followed by the full stop of a sentence, but must not be the beginning of a longer one.
        Pattern placeholder = Pattern.compile("@skills/connector-" + Pattern.quote(name) + "(?!\\.?[A-Za-z0-9_-])");
        String replaced = placeholder.matcher(text).replaceAll(Matcher.quoteReplacement(directory.toString()));
        if (!replaced.equals(text)) {
            Files.writeString(document, replaced, StandardCharsets.UTF_8);
        }
    }
}
