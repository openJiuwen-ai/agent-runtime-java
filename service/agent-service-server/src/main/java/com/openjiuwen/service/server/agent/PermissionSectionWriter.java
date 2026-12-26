/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The line-level edit of the {@code permissions} section of one {@code config.yaml} text: locates the
 * section with the snakeyaml parser, then replaces its lines with a fresh block-style rendering of the
 * new section while copying every other line of the file unchanged.
 *
 * <p>The section is rendered as a whole, so comments inside it are lost; comments outside it, including
 * the ones on the lines right above the {@code permissions:} key, are kept byte for byte. The reference
 * implementation replaces the section the same way with ruamel. A section that uses anchors, aliases or
 * flow style is refused, because its exact extent cannot be determined safely.
 *
 * <p>Line numbers in this class are 0-based and refer to the text split at line breaks.
 *
 * @since 2026-12-24
 */
final class PermissionSectionWriter {
    private static final String KEY_PERMISSIONS = "permissions";

    private final String eol;
    private final List<String> lines;

    private PermissionSectionWriter(String text) {
        this.eol = text.contains("\r\n") ? "\r\n" : "\n";
        this.lines = List.of(text.split("\r?\n", -1));
    }

    /**
     * The {@code permissions} section of a {@code config.yaml} text, as the policy methods read and write
     * it. Unlike the global layer, this is the section alone: the built-in policy is not under it.
     *
     * @param text the content of the file
     * @return the section, or an empty map when the file has none or cannot be read as a mapping
     */
    static Map<String, Object> sectionOf(String text) {
        Object root;
        try {
            root = new Yaml(new LoaderOptions().setProcessComments(true)).load(text);
        } catch (RuntimeException error) {
            throw new ConfigWriteException("config.yaml is not valid YAML: " + error.getMessage());
        }
        if (!(root instanceof Map<?, ?> mapping)) {
            return new LinkedHashMap<>();
        }
        return mapping.get(KEY_PERMISSIONS) instanceof Map<?, ?> section
            ? PermissionCompose.deepCopy(section) : new LinkedHashMap<>();
    }

    /**
     * Builds the new text of {@code config.yaml} with the given section in place of the current one.
     *
     * @param text the current content of the file
     * @param section the new {@code permissions} section, in the shape the policy methods read and write
     * @return the new content
     * @throws ConfigWriteException when the file is not a YAML mapping, or the current section cannot be
     *     replaced safely, or the section holds a value that cannot be rendered
     */
    static String replace(String text, Map<String, Object> section) {
        return new PermissionSectionWriter(text).apply(section);
    }

    private String apply(Map<String, Object> section) {
        String rendered = render(section);
        Location location = locate();
        List<String> out = new ArrayList<>(lines.size() + 32);
        if (location == null) {
            return append(rendered);
        }
        // The section spans from the line of its key to the line before the next key at the same or a
        // shallower indentation. The comment lines above that next key describe it, so they stay.
        out.addAll(lines.subList(0, location.keyLine()));
        if (!rendered.isEmpty()) {
            out.add(KEY_PERMISSIONS + ":");
            out.addAll(indent(rendered, 2));
        } else {
            // An empty section keeps its key, written in flow style so that the key keeps a mapping as
            // its value.
            out.add(KEY_PERMISSIONS + ": {}");
        }
        out.addAll(lines.subList(location.endLine(), lines.size()));
        return String.join(eol, out);
    }

    /**
     * The text for a file that has no {@code permissions} key yet: the section goes at the end.
     *
     * @param rendered the rendered section
     * @return the text of the whole file
     */
    private String append(String rendered) {
        List<String> out = new ArrayList<>(lines);
        // Drop the empty element that stands for the final line break; it is put back below.
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) {
            out.remove(out.size() - 1);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) {
            out.remove(out.size() - 1);
        }
        if (!out.isEmpty()) {
            out.add("");
        }
        if (rendered.isEmpty()) {
            out.add(KEY_PERMISSIONS + ": {}");
        } else {
            out.add(KEY_PERMISSIONS + ":");
            out.addAll(indent(rendered, 2));
        }
        return String.join(eol, out) + eol;
    }

    /** Where the section is written, or null when the file has no {@code permissions} key. */
    private record Location(int keyLine, int endLine) {
    }

    /**
     * Parses the text and locates the {@code permissions} section.
     *
     * @return the location, or null when the file has no such key
     * @throws ConfigWriteException when the file is not a mapping or the section cannot be replaced safely
     */
    private Location locate() {
        Node root;
        try {
            root = new Yaml(new LoaderOptions().setProcessComments(true))
                    .compose(new StringReader(String.join(eol, lines)));
        } catch (RuntimeException error) {
            throw new ConfigWriteException("config.yaml is not valid YAML: " + error.getMessage());
        }
        if (root == null) {
            // An empty file, or one made of comments only.
            return null;
        }
        if (!(root instanceof MappingNode mapping)) {
            throw new ConfigWriteException("config.yaml is not a YAML mapping");
        }
        ScalarNode key = null;
        Node value = null;
        for (NodeTuple tuple : mapping.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode candidate
                    && KEY_PERMISSIONS.equals(candidate.getValue())) {
                key = candidate;
                value = tuple.getValueNode();
            }
        }
        if (key == null) {
            return null;
        }
        if (!(value instanceof MappingNode section)) {
            throw new ConfigWriteException("permissions must be a mapping");
        }
        rejectAnchors(section);
        if (section.getValue().isEmpty()) {
            // "permissions: {}" is the form the gateway's own configuration file uses: an empty section
            // written in flow style. It has no lines of its own, so only the key line is replaced. A flow
            // style section with entries is refused below.
            return new Location(key.getStartMark().getLine(), key.getStartMark().getLine() + 1);
        }
        if (section.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
            throw new ConfigWriteException("permissions is written in flow style");
        }
        int keyLine = key.getStartMark().getLine();
        Mark end = section.getEndMark();
        int endLine = end.getLine();
        if (endLine >= lines.size()) {
            return new Location(keyLine, lines.size());
        }
        // The end mark sits on the line of the next key at the top level, or on the first comment line of
        // the block above that key. Walk back over the comment lines, and over the blank lines between
        // them and the section, so that the comment block stays with the key it describes.
        int next = endLine;
        while (next + 1 < lines.size() && isComment(lines.get(next))) {
            next++;
        }
        while (next - 1 > keyLine && (lines.get(next - 1).isBlank() || isComment(lines.get(next - 1)))) {
            next--;
        }
        return new Location(keyLine, next);
    }

    private static boolean isComment(String line) {
        return line.stripLeading().startsWith("#");
    }

    /**
     * Renders the section in block style at indentation zero. A null value is written as an empty map, the
     * way the overlay rule reads a deleted key; an empty list is written as {@code []} and an empty map as
     * {@code {}} so that the key keeps a value of the right kind.
     *
     * @param section the section to render; a null value is rendered as an empty map
     * @return the rendered section, or an empty string when there is nothing to render
     */
    private static String render(Map<String, Object> section) {
        if (section == null || section.isEmpty()) {
            return "";
        }
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Object> entry : section.entrySet()) {
            renderMappingEntry(entry.getKey(), entry.getValue(), 0, out);
        }
        return String.join("\n", out);
    }

    private static void renderMappingEntry(String key, Object value, int indent, List<String> out) {
        String pad = " ".repeat(indent);
        String renderedKey = key;
        // Keys are written as plain as scalars are; a key YAML would not read back unchanged is quoted.
        if (needsQuoting(renderedKey)) {
            renderedKey = YamlScalars.format(renderedKey);
        }
        if (value == null) {
            // A null inside a section is a key without a value; the policy methods drop such keys before
            // writing, so this only guards a section built elsewhere.
            out.add(pad + renderedKey + ":");
            return;
        }
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.add(pad + renderedKey + ": {}");
                return;
            }
            out.add(pad + renderedKey + ":");
            for (Map.Entry<?, ?> inner : map.entrySet()) {
                renderMappingEntry(String.valueOf(inner.getKey()), inner.getValue(), indent + 2, out);
            }
            return;
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                out.add(pad + renderedKey + ": []");
                return;
            }
            out.add(pad + renderedKey + ":");
            for (Object item : list) {
                renderItem(item, indent + 2, out);
            }
            return;
        }
        out.add(pad + renderedKey + ": " + YamlScalars.format(value));
    }

    /**
     * Renders one item of a sequence. An item that is a mapping starts on the dash line.
     *
     * @param item one entry of a list
     * @param indent the indentation of the item, in spaces
     * @param out the lines of the output, the item is appended to it
     */
    private static void renderItem(Object item, int indent, List<String> out) {
        String pad = " ".repeat(indent);
        if (item instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.add(pad + "- {}");
                return;
            }
            // The item's entries are rendered two columns deeper than the dash line, so they all belong to
            // the mapping the dash starts. The first line exchanges those two columns for the dash.
            List<String> body = new ArrayList<>();
            for (Map.Entry<?, ?> inner : map.entrySet()) {
                renderMappingEntry(String.valueOf(inner.getKey()), inner.getValue(), indent + 2, body);
            }
            for (int index = 0; index < body.size(); index++) {
                String line = body.get(index);
                out.add(index == 0 ? pad + "- " + line.substring(pad.length() + 2) : line);
            }
            return;
        }
        if (item instanceof List<?> inner) {
            // A nested sequence is written on the dash line in flow style; the policy sections hold
            // none, so this is a guard rather than a supported shape.
            throw new ConfigWriteException("nested sequences cannot be written in permissions");
        }
        out.add(pad + "- " + YamlScalars.format(item));
    }

    private static List<String> indent(String rendered, int columns) {
        String pad = " ".repeat(columns);
        return rendered.lines().map(line -> line.isEmpty() ? line : pad + line).toList();
    }

    private static boolean needsQuoting(String key) {
        if (key.isEmpty()) {
            return true;
        }
        try {
            Object loaded = new Yaml().load("k: " + key);
            return !(loaded instanceof Map<?, ?> map) || !key.equals(String.valueOf(map.get("k")));
        } catch (RuntimeException error) {
            return true;
        }
    }

    private static String scalar(Node node) {
        return node instanceof ScalarNode scalar ? scalar.getValue() : null;
    }

    private static void rejectAnchors(Node node) {
        if (node == null) {
            return;
        }
        if (node.getAnchor() != null) {
            throw new ConfigWriteException("anchors and aliases cannot be edited in place");
        }
        if (node instanceof MappingNode mapping) {
            for (NodeTuple tuple : mapping.getValue()) {
                rejectAnchors(tuple.getKeyNode());
                rejectAnchors(tuple.getValueNode());
            }
        } else if (node instanceof SequenceNode sequence) {
            for (Node element : sequence.getValue()) {
                rejectAnchors(element);
            }
        }
    }
}
