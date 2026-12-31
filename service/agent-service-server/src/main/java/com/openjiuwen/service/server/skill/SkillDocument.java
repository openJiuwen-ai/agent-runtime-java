/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillManifest;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One skill directory as read from disk.
 *
 * <p>Reading never fails: agent-core also loads a skill whose front matter or name is not acceptable for an import, so
 * the user must see it and be able to disable or delete it.
 *
 * @param directory the skill directory
 * @param name directory name, the identity of the skill in the ledger and in every RPC
 * @param agentName name under which agent-core offers the skill to the model
 * @param description front matter description, may be empty
 * @param frontMatter front matter entries, plain texts when the manifest is not valid
 * @param body text after the front matter, the whole text when the manifest is not valid
 * @since 2026-12-23
 */
record SkillDocument(Path directory, String name, String agentName, String description,
        Map<String, Object> frontMatter, String body) {
    /** Main file of a skill. */
    static final String FILE_NAME = "SKILL.md";

    /** Version archive of the Python kernel inside a skill directory. */
    static final String ARCHIVE = ".archive";

    private static final Logger log = LoggerFactory.getLogger(SkillDocument.class);
    private static final String DISPLAY_FILE_NAME = "skill_display.md";

    /**
     * Reads a skill directory.
     *
     * @param directory directory holding {@code SKILL.md}
     * @return the skill
     */
    static SkillDocument read(Path directory) {
        String name = directory.getFileName().toString();
        String text = "";
        try {
            text = new String(Files.readAllBytes(directory.resolve(FILE_NAME)), StandardCharsets.UTF_8);
        } catch (IOException error) {
            log.warn("Cannot read the main file of a skill, skill={}", name, error);
        }
        Map<String, String> lines = SkillPackages.readAsAgentCore(text);
        String agentName = lines.getOrDefault("name", "").isBlank() ? name : lines.get("name");
        try {
            SkillManifest manifest = SkillPackages.readPublishedManifest(directory);
            return new SkillDocument(directory, name, agentName, manifest.description(), manifest.frontMatter(),
                    manifest.body());
        } catch (SkillPackageException error) {
            log.debug("Skill has no valid front matter, skill={}", name, error);
            return new SkillDocument(directory, name, agentName, lines.getOrDefault("description", ""),
                    Map.copyOf(lines), text);
        }
    }

    /**
     * Returns every name the skill goes by: directory, agent-core and front matter.
     *
     * @return every name the skill goes by: directory, agent-core and front matter
     */
    Set<String> names() {
        Set<String> names = new LinkedHashSet<>(List.of(name, agentName));
        if (frontMatter.get("name") instanceof String declared && !declared.isBlank()) {
            names.add(declared.strip());
        }
        return names;
    }

    /**
     * Returns a front matter entry as text.
     *
     * @param key entry
     * @return the text, empty when the entry is missing or not a scalar
     */
    String text(String key) {
        Object value = frontMatter.get(key);
        return value instanceof String || value instanceof Number || value instanceof Boolean
                ? String.valueOf(value).strip() : "";
    }

    /**
     * Returns a front matter entry as a list.
     *
     * @param key entry holding a list or a comma separated text
     * @return the elements
     */
    List<String> list(String key) {
        Object value = frontMatter.get(key);
        List<?> elements = value instanceof List<?> list ? list
                : List.of(text(key).replaceAll("^\\[|]$", "").split(","));
        return elements.stream().filter(element -> element != null).map(element -> element.toString().strip())
                .filter(element -> !element.isEmpty()).toList();
    }

    /**
     * Returns the type of the skill: {@code skillpack}, {@code swarm_skill} or {@code skill}.
     *
     * @return {@code skillpack}, {@code swarm_skill} or {@code skill}
     */
    String type() {
        return switch (text("kind").toLowerCase(Locale.ROOT)) {
            case "skillpack" -> "skillpack";
            case "swarm-skill", "team-skill" -> "swarm_skill";
            default -> "skill";
        };
    }

    /**
     * Returns the suffix of a file name.
     *
     * @param file the file
     * @return the lower-case suffix with its dot, empty when there is none
     */
    static String suffix(Path file) {
        String fileName = file.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot).toLowerCase(Locale.ROOT);
    }

    /**
     * Returns the texts of {@code skill_display.md}, empty when the skill has none.
     *
     * @return the texts of {@code skill_display.md}, empty when the skill has none
     */
    Map<String, String> display() {
        Path file = directory.resolve(DISPLAY_FILE_NAME);
        Map<String, String> texts = new LinkedHashMap<>();
        if (Files.isRegularFile(file)) {
            try {
                SkillPackages.readFrontMatter(Files.readString(file)).forEach((key, value) -> {
                    if (value != null && !value.toString().isBlank()) {
                        texts.put(key, value.toString().strip());
                    }
                });
            } catch (IOException | SkillPackageException error) {
                log.debug("Skill has unusable display texts, skill={}", name, error);
            }
        }
        return texts;
    }
}
