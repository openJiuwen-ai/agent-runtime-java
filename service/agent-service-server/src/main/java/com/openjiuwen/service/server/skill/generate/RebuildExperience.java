/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The experience collected for a skill in its {@code evolutions.json}, as far as a rebuild needs it.
 *
 * <p>Source of format, filter and limits: {@code openjiuwen/agent_evolving/checkpointing/types.py} and
 * {@code experience/rebuild.py} of <a href="https://gitcode.com/openJiuwen/agent-core">agent-core</a> (code
 * repository).
 *
 * @since 2026-12-28
 */
public final class RebuildExperience {
    /** File inside a skill directory. */
    static final String FILE_NAME = "evolutions.json";

    /** Records with a lower score are not used. */
    static final double MIN_SCORE = 0.5;

    private static final Logger log = LoggerFactory.getLogger(RebuildExperience.class);
    private static final double DEFAULT_SCORE = 0.6;
    private static final int MAX_RECORDS = 40;
    private static final int MAX_CHARACTERS = 20_000;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final byte[] content;
    private final List<Item> items;

    private RebuildExperience(byte[] content, List<Item> items) {
        this.content = content;
        this.items = items;
    }

    /**
     * Tells whether a skill has experience, which is when the WebUI offers the rebuild.
     *
     * @param skillDirectory the skill
     * @return true when its file is readable and has an entry
     */
    public static boolean existsIn(Path skillDirectory) {
        Path file = skillDirectory.resolve(FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return !entriesOf(Files.readAllBytes(file)).isEmpty();
        } catch (IOException error) {
            // The text of a parser error quotes the file.
            log.debug("The experience of a skill cannot be read, skill={}", skillDirectory.getFileName());
            return false;
        }
    }

    private static JsonNode entriesOf(byte[] content) throws IOException {
        JsonNode root = MAPPER.readTree(content);
        JsonNode entries = root == null ? MAPPER.missingNode() : root.path("entries");
        return entries.isArray() ? entries : MAPPER.createArrayNode();
    }

    /**
     * Reads the experience of a skill.
     *
     * @param skillDirectory the skill
     * @return the experience, with at least one record in the file
     * @throws SkillPackageException when there is none
     */
    static RebuildExperience read(Path skillDirectory) {
        Path file = skillDirectory.resolve(FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw RebuildJob.failure("无 evolutions.json，无法 rebuild");
        }
        byte[] content;
        JsonNode entries;
        try {
            content = Files.readAllBytes(file);
            entries = entriesOf(content);
        } catch (IOException error) {
            log.warn("The experience of a skill cannot be read, skill={}", skillDirectory.getFileName());
            throw RebuildJob.failure("evolutions.json 无效");
        }
        if (entries.isEmpty()) {
            throw RebuildJob.failure("没有可应用的待固化经验");
        }
        List<Item> items = new ArrayList<>();
        for (JsonNode entry : entries) {
            Item item = Item.of(entry);
            if (entry.isObject() && item.score() >= MIN_SCORE
                    && entry.path("change").path("skip_reason").asText("").isEmpty()) {
                items.add(item);
            }
        }
        items.sort(Comparator.comparingDouble(Item::score).thenComparing(Item::timestamp).reversed());
        return new RebuildExperience(content, items);
    }

    /**
     * Returns a copy of the file for the draft of the agent and for the rollback pair.
     *
     * @return the file as it was read
     */
    byte[] content() {
        return content.clone();
    }

    /**
     * Tells whether a record passed the filter for low scores and skipped changes.
     *
     * @return true when a record is good enough to be worked into the skill
     */
    boolean isUsable() {
        return !items.isEmpty();
    }

    /**
     * Writes the records for the agent, the best first. Those beyond the limits are only named.
     *
     * @return the text
     */
    String describe() {
        List<String> lines = new ArrayList<>(List.of("Deterministic Rebuild Context:"));
        int remaining = MAX_CHARACTERS;
        int index = 0;
        while (index < items.size() && index < MAX_RECORDS && remaining > 0) {
            Item item = items.get(index);
            String text = clip(item.content(), remaining);
            remaining -= text.codePointCount(0, text.length());
            lines.add("\n[" + item.id() + "] " + item.summary() + "\ntarget=" + item.target() + " section="
                    + item.section() + " score=" + item.score() + "\n" + text);
            index++;
        }
        if (index < items.size()) {
            lines.add("\nOverflow Summary Index:");
            items.subList(index, items.size()).forEach(item -> lines.add("- " + item.id() + " | " + item.summary()
                    + " | target=" + item.target() + " | section=" + item.section() + " | score=" + item.score()
                    + " | updated_at=" + item.timestamp()));
            lines.add("Read overflow details only if they are needed for the rebuild.");
        }
        return String.join("\n", lines);
    }

    private static String clip(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit ? text
                : text.substring(0, text.offsetByCodePoints(0, limit));
    }

    private record Item(String id, String summary, String target, String section, double score, String timestamp,
            String content) {
        static Item of(JsonNode entry) {
            JsonNode change = entry.path("change");
            return new Item(entry.path("id").asText(""), entry.path("summary").asText(""),
                    change.path("target").asText("body"), change.path("section").asText("Troubleshooting"),
                    entry.path("score").asDouble(DEFAULT_SCORE), entry.path("timestamp").asText(""),
                    change.path("content").asText(""));
        }
    }
}
