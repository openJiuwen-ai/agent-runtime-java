/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Reads the gateway's {@code .env} file, the place the personal edition keeps model credentials.
 *
 * <p>The gateway never stores an API key in {@code config.yaml}. When a user saves a key in the settings panel
 * it is written to {@code <config directory>/.env} as {@code API_KEY=...} (see the gateway's
 * {@code config_set_handlers.py}), and the gateway loads that file into its own process environment at startup.
 * The Java instance is a separate process and does not inherit it, so without this reader the model would look
 * unconfigured although the user has just set it up.
 *
 * <p>Only the subset the file actually uses is supported: {@code KEY=value} lines, {@code #} comments, blank
 * lines, single or double quotes around the value, and {@code export} in front of the key. Values are taken
 * literally; variable references inside a value are not expanded. A missing file is an empty environment, not
 * an error, because a deployment may legitimately pass credentials through the process environment instead.
 *
 * <p>The file is re-read on every lookup and the parse is cached by content, so a key saved by the settings
 * panel takes effect on the next request without a restart.
 *
 * @since 2026-12-19
 */
public final class DotEnv {

    private final Path file;
    private volatile CacheEntry cache;

    /**
     * Creates a reader for the given file.
     *
     * @param file path of the {@code .env} file
     */
    public DotEnv(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    /**
     * Returns the file this reader consults.
     *
     * @return the file this reader consults
     */
    public Path file() {
        return file;
    }

    /**
     * Whether the file is a readable regular file.
     *
     * @return true when the file exists
     */
    public boolean exists() {
        return Files.isRegularFile(file) && Files.isReadable(file);
    }

    /**
     * Looks a key up in the file.
     *
     * @param name key, case sensitive
     * @return the value, empty when the file or the key is missing
     */
    public String get(String name) {
        return values().getOrDefault(name, "");
    }

    /**
     * Every key and value of the file.
     *
     * @return an immutable copy, empty when the file is missing
     */
    public Map<String, String> values() {
        if (!exists()) {
            return Map.of();
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException error) {
            throw new ModelConfigException("Failed to read " + file, error);
        }
        CacheEntry cached = cache;
        if (cached != null && Arrays.equals(cached.bytes(), bytes)) {
            return cached.values();
        }
        Map<String, String> parsed = parse(new String(bytes, StandardCharsets.UTF_8));
        cache = new CacheEntry(bytes, parsed);
        return parsed;
    }

    /**
     * Parses the text of a {@code .env} file.
     *
     * @param text file content
     * @return the key-value pairs in file order, later duplicates win
     */
    static Map<String, String> parse(String text) {
        Map<String, String> values = new HashMap<>();
        for (String rawLine : text.split("\\r?\\n", -1)) {
            Optional<Map.Entry<String, String>> entry = parseLine(rawLine);
            entry.ifPresent(e -> values.put(e.getKey(), e.getValue()));
        }
        return Map.copyOf(values);
    }

    private static Optional<Map.Entry<String, String>> parseLine(String rawLine) {
        String line = rawLine.strip();
        if (line.isEmpty() || line.startsWith("#")) {
            return Optional.empty();
        }
        int separator = line.indexOf('=');
        if (separator <= 0) {
            return Optional.empty();
        }
        String key = line.substring(0, separator).strip();
        if (key.startsWith("export ") || key.startsWith("export\t")) {
            key = key.substring("export".length()).strip();
        }
        if (key.isEmpty()) {
            return Optional.empty();
        }
        String value = unquote(line.substring(separator + 1).strip());
        return Optional.of(new AbstractMap.SimpleImmutableEntry<>(key, value));
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    /** Parsed file content keyed on the bytes it was parsed from. */
    private record CacheEntry(byte[] bytes, Map<String, String> values) {
    }
}
