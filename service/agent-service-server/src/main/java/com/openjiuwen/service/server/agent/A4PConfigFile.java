/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads and updates the {@code a4p} section of the personal edition {@code config.yaml} while keeping every
 * other line of the file unchanged.
 *
 * @since 2026-12-30
 */
final class A4PConfigFile {
    private static final String KEY = "a4p";

    private A4PConfigFile() {
    }

    /**
     * Reads the {@code a4p} section. A missing or malformed file answers an empty map.
     *
     * @param file path of config.yaml
     * @return section copy
     */
    static Map<String, Object> read(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException error) {
            return new LinkedHashMap<>();
        }
        return sectionOf(text);
    }

    private static Map<String, Object> sectionOf(String text) {
        try {
            Object root = new Yaml(new LoaderOptions().setProcessComments(true)).load(text);
            if (root instanceof Map<?, ?> mapping && mapping.get(KEY) instanceof Map<?, ?> section) {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : section.entrySet()) {
                    out.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                return out;
            }
        } catch (YAMLException | IllegalArgumentException error) {
            return new LinkedHashMap<>();
        }
        return new LinkedHashMap<>();
    }

    /**
     * Updates {@code a4p.enabled} in the configuration file under the gateway config lock.
     *
     * @param file path of config.yaml
     * @param isEnabled new value
     * @throws ConfigWriteException when the file cannot be written safely
     */
    static void writeEnabled(Path file, boolean isEnabled) {
        Path target = file.toAbsolutePath().normalize();
        Path directory = target.getParent();
        if (directory == null) {
            throw new ConfigWriteException("config.yaml has no parent directory");
        }
        ConfigFileLock.withLock(directory, () -> {
            String text;
            try {
                text = Files.exists(target) ? Files.readString(target, StandardCharsets.UTF_8) : "";
            } catch (IOException error) {
                throw new ConfigWriteException("config.yaml cannot be read: " + error.getMessage(), error);
            }
            Map<String, Object> section = sectionOf(text);
            section.put("enabled", isEnabled);
            String updated = replace(text, section);
            writeAtomically(target, updated);
            return null;
        });
    }

    private static String replace(String text, Map<String, Object> section) {
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(List.of(text.split("\r?\n", -1)));
        List<String> rendered = render(section);
        Optional<Location> located = locate(lines, eol);
        List<String> out = new ArrayList<>(lines.size() + 8);
        if (located.isEmpty()) {
            if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
                lines.remove(lines.size() - 1);
            }
            while (!lines.isEmpty() && lines.get(lines.size() - 1).isBlank()) {
                lines.remove(lines.size() - 1);
            }
            if (!lines.isEmpty()) {
                out.add("");
            }
            out.addAll(lines);
            out.add(KEY + ":");
            out.addAll(rendered);
            return String.join(eol, out) + eol;
        }
        Location location = located.get();
        out.addAll(lines.subList(0, location.start()));
        out.add(KEY + ":");
        out.addAll(rendered);
        if (location.end() <= lines.size()) {
            out.addAll(lines.subList(location.end(), lines.size()));
        }
        return String.join(eol, out);
    }

    private static Optional<Location> locate(List<String> lines, String eol) {
        Node root;
        try {
            root = new Yaml(new LoaderOptions().setProcessComments(true))
                    .compose(new StringReader(String.join(eol, lines)));
        } catch (YAMLException | IllegalArgumentException error) {
            throw new ConfigWriteException("config.yaml is not valid YAML: " + error.getMessage(), error);
        }
        if (root == null) {
            return Optional.empty();
        }
        if (!(root instanceof MappingNode mapping)) {
            throw new ConfigWriteException("config.yaml is not a YAML mapping");
        }
        ScalarNode key = null;
        Node value = null;
        for (NodeTuple tuple : mapping.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode candidate && KEY.equals(candidate.getValue())) {
                key = candidate;
                value = tuple.getValueNode();
            }
        }
        if (key == null || value == null) {
            return Optional.empty();
        }
        int keyLine = key.getStartMark().getLine();
        if (!(value instanceof MappingNode section)) {
            // A scalar or null value is replaced as a single line.
            return Optional.of(new Location(keyLine, Math.min(lines.size(), keyLine + 1)));
        }
        Mark end = section.getEndMark();
        int endLine = end.getLine();
        if (section.getValue().isEmpty() || section.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
            return Optional.of(new Location(keyLine, Math.min(lines.size(), keyLine + 1)));
        }
        if (endLine > lines.size()) {
            endLine = lines.size();
        }
        while (endLine < lines.size() && isComment(lines.get(endLine))) {
            endLine++;
        }
        while (endLine - 1 > keyLine && (lines.get(endLine - 1).isBlank()
                || isComment(lines.get(endLine - 1)))) {
            endLine--;
        }
        return Optional.of(new Location(keyLine, endLine));
    }

    private static boolean isComment(String line) {
        return line.stripLeading().startsWith("#");
    }

    private static List<String> render(Map<String, Object> section) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Object> entry : section.entrySet()) {
            out.add("  " + entry.getKey() + ": " + scalar(entry.getValue()));
        }
        return out;
    }

    private static String scalar(Object value) {
        if (value instanceof Boolean isFlag) {
            return isFlag ? "true" : "false";
        }
        if (value instanceof Number number) {
            return number.toString();
        }
        if (value == null) {
            return "null";
        }
        String text = String.valueOf(value);
        if (text.isEmpty() || text.chars().anyMatch(ch -> ": #{}[],&*!|>'\"%@`".indexOf(ch) >= 0)
                || text.startsWith("-") || text.startsWith(" ") || text.endsWith(" ")) {
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return text;
    }

    private static void writeAtomically(Path target, String text) {
        try {
            Path parent = target.getParent();
            Files.createDirectories(parent);
            Path temporary = Files.createTempFile(parent, ".config-", ".tmp");
            try {
                Files.writeString(temporary, text, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException error) {
            throw new ConfigWriteException("config.yaml cannot be written: " + error.getMessage(), error);
        }
    }

    private record Location(int start, int end) {
    }
}
