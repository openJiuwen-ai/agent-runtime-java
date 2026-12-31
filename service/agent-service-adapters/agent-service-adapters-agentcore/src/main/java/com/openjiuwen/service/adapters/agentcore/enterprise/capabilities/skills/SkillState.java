/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The installation ledger of a workspace's skills (the relevant part of the Python
 * {@code SkillManager} state, {@code skills_state.json}).
 *
 * <p>The file keeps its other sections ({@code marketplaces}, {@code local_skills}) untouched; only
 * {@code installed_plugins} is read and written here. A read-modify-write runs under a file lock and the
 * file is replaced atomically, the same way Python persists it.
 *
 * @since 2026-12-23
 */
public final class SkillState {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final Path skillsDir;
    private final Path file;

    /**
     * Creates the state of one workspace.
     *
     * @param skillsDir the {@code skills} directory of one workspace
     */
    public SkillState(Path skillsDir) {
        this.skillsDir = skillsDir.toAbsolutePath().normalize();
        this.file = this.skillsDir.resolve("skills_state.json");
    }

    /**
     * Returns the state file.
     *
     * @return the state file
     */
    public Path file() {
        return file;
    }

    /**
     * Returns the directory a record names. The ledger lies in the workspace of the tenant, so its values are not
     * trusted: only a direct child of the skills directory counts, and never the ledger itself.
     *
     * @param record a record of the ledger
     * @return the directory, which may not exist; empty when the record names none
     */
    Optional<Path> directoryOf(Map<String, Object> record) {
        String entity = text(record.get("entity_dir"));
        String name = entity.isEmpty() ? text(record.get("name")) : entity;
        boolean isPlain = !name.isEmpty() && !isRelativeStep(name) && !hasPathCharacter(name)
                && !name.toLowerCase(Locale.ROOT).contains(file.getFileName().toString());
        return isPlain ? Optional.of(skillsDir.resolve(name)).filter(path -> skillsDir.equals(path.getParent()))
                : Optional.empty();
    }

    private static boolean isRelativeStep(String name) {
        return ".".equals(name) || "..".equals(name);
    }

    private static boolean hasPathCharacter(String name) {
        return name.contains("/") || name.contains("\\") || name.contains(":") || name.indexOf('\0') >= 0;
    }

    /**
     * Reads the installed skill records.
     *
     * @return the installed skill records
     */
    public List<Map<String, Object>> records() {
        Map<String, Object> state = read();
        List<Map<String, Object>> records = new ArrayList<>();
        if (state.get("installed_plugins") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> values) {
                    Map<String, Object> record = new LinkedHashMap<>();
                    values.forEach((key, value) -> record.put(String.valueOf(key), value));
                    records.add(record);
                }
            }
        }
        return records;
    }

    /**
     * Finds the record installed as one name.
     *
     * @param name the name the record was installed as
     * @return the record installed as one name, empty when there is none
     */
    public Optional<Map<String, Object>> findByName(String name) {
        return records().stream().filter(record -> name.equals(text(record.get("name")))).findFirst();
    }

    /**
     * Adds or replaces a record by name, under the file lock.
     *
     * @param record the record to store
     */
    public void put(Map<String, Object> record) {
        String name = text(record.get("name"));
        if (name.isEmpty()) {
            throw new IllegalArgumentException("skill record needs a name");
        }
        mutate(state -> {
            List<Object> records = list(state);
            for (int index = 0; index < records.size(); index++) {
                if (records.get(index) instanceof Map<?, ?> existing
                        && name.equals(text(existing.get("name")))) {
                    records.set(index, new LinkedHashMap<>(record));
                    return;
                }
            }
            records.add(new LinkedHashMap<>(record));
        });
    }

    /**
     * Removes the record of one name, under the file lock.
     *
     * @param name the name the record was installed as
     * @return whether a record was removed
     */
    public boolean remove(String name) {
        boolean[] removed = {false};
        mutate(state -> {
            List<Object> records = list(state);
            boolean isChanged = records.removeIf(record -> record instanceof Map<?, ?> existing
                    && name.equals(text(existing.get("name"))));
            if (isChanged) {
                removed[0] = true;
            }
        });
        return removed[0];
    }

    private void mutate(java.util.function.Consumer<Map<String, Object>> change) {
        try {
            // Before JDK 20 createDirectories refuses a link to a directory (JDK-8294193).
            if (!Files.isDirectory(skillsDir)) {
                Files.createDirectories(skillsDir);
            }
            Path lockFile = skillsDir.resolve("." + file.getFileName() + ".lock");
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE)) {
                FileLock lock = channel.lock();
                try {
                    Map<String, Object> state = read();
                    change.accept(state);
                    write(state);
                } finally {
                    lock.release();
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("skills_state.json cannot be written: " + file, error);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Map<String, Object> state) {
        Object raw = state.get("installed_plugins");
        List<Object> records;
        if (raw instanceof List<?> items) {
            records = new ArrayList<>(items);
        } else {
            records = new ArrayList<>();
        }
        state.put("installed_plugins", records);
        return records;
    }

    private Map<String, Object> read() {
        if (!Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> state = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            return state == null ? new LinkedHashMap<>() : state;
        } catch (IOException | RuntimeException error) {
            // An unreadable state reads as empty, as the Python loader's fallback does.
            return new LinkedHashMap<>();
        }
    }

    private void write(Map<String, Object> state) throws IOException {
        Map<String, Object> sorted = new LinkedHashMap<>(state);
        Path temporary = Files.createTempFile(skillsDir, "." + file.getFileName() + ".", ".tmp");
        try {
            Files.writeString(temporary, JSON.writeValueAsString(sorted) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
