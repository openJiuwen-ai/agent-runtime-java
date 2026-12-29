/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The content of {@code skills_state.json}, the ledger shared with the Python kernel.
 *
 * <p>The whole document is kept as a tree and written back, so keys this class does not know survive. The document may
 * hold a hub token: neither its content nor a parser message, which can quote it, may reach a log or a caller.
 *
 * @since 2026-12-23
 */
final class SkillLedger {
    /** File name inside the managed skills directory. */
    static final String FILE_NAME = "skills_state.json";

    /** Ledger source type of a skill an administrator manages. */
    static final String TYPE_PREBUILT = "prebuilt";

    /** Ledger source type and source of a skill the product ships. */
    static final String TYPE_BUILTIN = "builtin";

    /** Ledger source type of everything the user may change. */
    static final String TYPE_USER = "user";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LOCAL_SKILLS = "local_skills";
    private static final String INSTALLED = "installed_plugins";
    private static final String CONFIGS = "skill_configs";
    private static final String NAME = "name";
    private static final String SOURCE = "source";
    private static final String ENABLED = "enabled";
    private static final List<String> INSTALLATION_FIELDS = List.of("installation_id", "source_id", "skill_id",
            "version_id", "installed_at", "updated_at", "author", "market_display_name");

    private final Path file;
    private final ObjectNode root;

    private SkillLedger(Path file, ObjectNode root) {
        this.file = file;
        this.root = root;
    }

    /**
     * Reads the ledger.
     *
     * @param skillsDirectory managed skills directory
     * @return the ledger, empty when the file does not exist yet
     * @throws SkillStoreException when the file exists and is not a ledger
     */
    static SkillLedger read(Path skillsDirectory) {
        Path file = skillsDirectory.resolve(FILE_NAME);
        if (!Files.exists(file)) {
            ObjectNode empty = MAPPER.createObjectNode();
            empty.putArray("marketplaces");
            empty.putArray(INSTALLED);
            empty.putArray(LOCAL_SKILLS);
            return new SkillLedger(file, empty);
        }
        JsonNode content;
        try {
            content = MAPPER.readTree(Files.readAllBytes(file));
        } catch (IOException ignored) {
            // The cause is dropped on purpose: a parser message quotes the document, which may hold a token.
            throw unreadable(file);
        }
        if (!(content instanceof ObjectNode object) || isWrong(object.get(LOCAL_SKILLS), true)
                || isWrong(object.get(INSTALLED), true) || isWrong(object.get(CONFIGS), false)) {
            throw unreadable(file);
        }
        return new SkillLedger(file, object);
    }

    /**
     * An empty ledger for reading only, used when the real one cannot be read.
     *
     * @return the ledger
     */
    static SkillLedger empty() {
        return new SkillLedger(null, MAPPER.createObjectNode());
    }

    private static boolean isWrong(JsonNode value, boolean isArrayExpected) {
        return value != null && !value.isNull() && !(isArrayExpected ? value.isArray() : value.isObject());
    }

    private static SkillStoreException unreadable(Path file) {
        return new SkillStoreException("The skill ledger cannot be read, repair or remove it first: " + file);
    }

    /**
     * Writes the ledger back atomically.
     *
     * @throws IOException when the file cannot be written
     */
    void write() throws IOException {
        FileTrees.replaceFile(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(root), file.getParent());
    }

    /**
     * Returns the names whose enabled flag is {@code false}.
     *
     * @return the names whose enabled flag is {@code false}
     */
    Set<String> disabledNames() {
        Set<String> names = new LinkedHashSet<>();
        root.path(CONFIGS).fields().forEachRemaining(entry -> {
            if (isDisabled(entry.getValue())) {
                names.add(entry.getKey());
            }
        });
        return names;
    }

    /**
     * Reads the enabled flag.
     *
     * @param name directory name of the skill
     * @return true unless the flag is false
     */
    boolean isEnabled(String name) {
        return !isDisabled(root.path(CONFIGS).path(name));
    }

    private static boolean isDisabled(JsonNode config) {
        JsonNode flag = config.path(ENABLED);
        return flag.isBoolean() && !flag.booleanValue();
    }

    /**
     * Sets the enabled flag.
     *
     * @param name directory name of the skill
     * @param isEnabled new value
     */
    void setEnabled(String name, boolean isEnabled) {
        ObjectNode configs = root.get(CONFIGS) instanceof ObjectNode existing ? existing : root.putObject(CONFIGS);
        ObjectNode config = configs.get(name) instanceof ObjectNode existing ? existing : configs.putObject(name);
        config.put(ENABLED, isEnabled);
    }

    /**
     * Returns a text of the records of a skill. An import record wins over an installation record.
     *
     * @param name directory name of the skill
     * @param key record key
     * @return the text, empty when no record has it
     */
    Optional<String> text(String name, String key) {
        return record(LOCAL_SKILLS, name).flatMap(entry -> text(entry, key))
                .or(() -> record(INSTALLED, name).flatMap(entry -> text(entry, key)));
    }

    /**
     * Returns what the installation record of a skill tells about its origin.
     *
     * @param name directory name of the skill
     * @return the fields the record has, empty for a skill without an installation record
     */
    Map<String, String> installation(String name) {
        Map<String, String> fields = new LinkedHashMap<>();
        record(INSTALLED, name).ifPresent(entry -> INSTALLATION_FIELDS.forEach(key ->
                text(entry, key).ifPresent(value -> fields.put(key, value))));
        return fields;
    }

    /**
     * Tells who manages an installed skill.
     *
     * @param name directory name of the skill
     * @return {@code prebuilt}, {@code builtin}, or {@code user} for everything the user may change
     */
    String sourceType(String name) {
        return record(INSTALLED, name).map(entry -> {
            String type = text(entry, "source_type").orElse("").toLowerCase(Locale.ROOT);
            if (type.isEmpty() && (hasText(entry, SOURCE, TYPE_BUILTIN) || hasText(entry, "marketplace", TYPE_BUILTIN)
                    || text(entry, "origin").orElse("").startsWith(TYPE_BUILTIN + ":"))) {
                return TYPE_BUILTIN;
            }
            return TYPE_PREBUILT.equals(type) || TYPE_BUILTIN.equals(type) ? type : TYPE_USER;
        }).orElse(TYPE_USER);
    }

    /**
     * Tells whether a record of the skill carries an origin.
     *
     * @param name directory name of the skill
     * @param origin origin to compare
     * @return true when an import or installation record matches
     */
    boolean hasOrigin(String name, String origin) {
        return record(LOCAL_SKILLS, name).filter(entry -> hasText(entry, "origin", origin)).isPresent()
                || record(INSTALLED, name).filter(entry -> hasText(entry, "origin", origin)).isPresent();
    }

    /**
     * Records an installation. A record is found by name, not by origin as in Python: all uploads share one origin and
     * would replace each other. Keys that are not given, among them unknown ones of an earlier record, stay.
     *
     * @param name directory name of the skill
     * @param local keys of the import record, null to leave that list alone
     * @param installation keys of the installation record, null to leave that list alone
     */
    void record(String name, Map<String, Object> local, Map<String, Object> installation) {
        String source = text(name, SOURCE).orElse("local");
        if (local != null) {
            ObjectNode entry = recordOrNew(LOCAL_SKILLS, name);
            entry.put(SOURCE, source);
            local.forEach((key, value) -> entry.set(key, MAPPER.valueToTree(value)));
        }
        if (installation != null) {
            ObjectNode entry = recordOrNew(INSTALLED, name);
            installation.forEach((key, value) -> entry.set(key, MAPPER.valueToTree(value)));
        }
    }

    private ObjectNode recordOrNew(String list, String name) {
        return record(list, name).orElseGet(() -> {
            ArrayNode records = root.get(list) instanceof ArrayNode existing ? existing : root.putArray(list);
            return records.addObject().put(NAME, name);
        });
    }

    /**
     * Returns the records of the skills that a market, a source or an administrator installed.
     *
     * @return copies of the installation records
     */
    List<Map<String, Object>> installations() {
        return copyOf(INSTALLED);
    }

    /**
     * Returns the records of the skills that the user imported or installed from a market.
     *
     * @return copies of the import records
     */
    List<Map<String, Object>> localRecords() {
        return copyOf(LOCAL_SKILLS);
    }

    private List<Map<String, Object>> copyOf(String list) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode entry : root.path(list)) {
            if (entry instanceof ObjectNode) {
                result.add(MAPPER.convertValue(entry, new TypeReference<LinkedHashMap<String, Object>>() {
                }));
            }
        }
        return result;
    }

    /**
     * Forgets a skill: its records and its enabled flag.
     *
     * @param name directory name of the skill
     */
    void remove(String name) {
        for (String list : new String[] {LOCAL_SKILLS, INSTALLED}) {
            if (root.get(list) instanceof ArrayNode records) {
                for (int index = records.size() - 1; index >= 0; index--) {
                    if (isRecordOf(records.get(index), name)) {
                        records.remove(index);
                    }
                }
            }
        }
        if (root.get(CONFIGS) instanceof ObjectNode configs) {
            configs.remove(name);
        }
    }

    private Optional<ObjectNode> record(String list, String name) {
        for (JsonNode entry : root.path(list)) {
            if (entry instanceof ObjectNode object && isRecordOf(object, name)) {
                return Optional.of(object);
            }
        }
        return Optional.empty();
    }

    /**
     * An installation record may name a directory that differs from the skill name.
     *
     * @param entry the installation record that is checked
     * @param name the name of the skill
     * @return whether the record is an installation record of the skill
     */
    private static boolean isRecordOf(JsonNode entry, String name) {
        return name.equals(text(entry, "entity_dir").or(() -> text(entry, NAME)).orElse(""));
    }

    private static boolean hasText(JsonNode entry, String key, String expected) {
        return text(entry, key).filter(expected::equals).isPresent();
    }

    private static Optional<String> text(JsonNode entry, String key) {
        JsonNode value = entry.path(key);
        return value.isTextual() && !value.textValue().isBlank() ? Optional.of(value.textValue().strip())
                : Optional.empty();
    }
}
