/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.comments.CommentLine;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.nodes.CollectionNode;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The line-level edit of one {@code config.yaml} text: locates {@code models.defaults} with the snakeyaml
 * parser, then rewrites that part of the text while copying every other line unchanged.
 *
 * <p>Line numbers in this class are 0-based and refer to {@link #lines}, the text split at line breaks.
 *
 * @since 2026-12-21
 */
final class ConfigFileEditor {
    private static final String KEY_MODELS = "models";
    private static final String KEY_DEFAULTS = "defaults";
    private static final String KEY_CLIENT = "model_client_config";
    private static final String KEY_REQUEST = "model_config_obj";

    private final String eol;
    private final List<String> lines;

    /** The "models" mapping, once located. Null when the file has no models key. */
    private MappingNode models;

    /** The "defaults:" key line, or -1 when the file has no models.defaults. */
    private int defaultsKeyLine = -1;

    /** Columns before the "defaults:" key. */
    private int defaultsIndent;

    /** The sequence node, once located. */
    private SequenceNode defaults;

    /** Columns before the "-" of an item, taken from the first existing item. -1 when there is none. */
    private int itemIndent = -1;
    private final List<Item> items = new ArrayList<>();

    ConfigFileEditor(String text) {
        this.eol = text.contains("\r\n") ? "\r\n" : "\n";
        this.lines = List.of(text.split("\r?\n", -1));
    }

    /** One existing entry of models.defaults and where its text starts. */
    private record Item(int startLine, int dashColumn, MappingNode node) {
    }

    /**
     * Builds the new text.
     *
     * @param entries the merged entries in submitted order
     * @return the new text
     */
    String apply(List<ConfigFileWriter.Entry> entries) {
        locate();
        if (defaultsKeyLine < 0) {
            return appendDefaultsSection(entries);
        }
        // The sequence spans from its first item to the mark of the key that follows it. Everything in that
        // range is replaced; lines before and after are copied as they are.
        int sequenceEnd = defaultsEndLine();
        List<String> out = new ArrayList<>(lines.size() + 32);
        out.addAll(lines.subList(0, firstItemLine()));
        int indent = itemIndent < 0 ? defaultsIndent + 2 : itemIndent;
        if (entries.isEmpty()) {
            // Nothing is left in the sequence. It is written in flow style, as the reference
            // implementation writes an empty list, so that the key keeps a sequence as its value.
            out.set(defaultsKeyLine, lines.get(defaultsKeyLine).replaceFirst(":\\s*(#.*)?$", ": []$1"));
        }
        for (ConfigFileWriter.Entry entry : entries) {
            if (entry.originIndex() != null && entry.originIndex() >= 0 && entry.originIndex() < items.size()) {
                int index = entry.originIndex();
                out.addAll(editInPlace(items.get(index), entry, textEnd(index, sequenceEnd)));
            } else {
                out.addAll(generate(entry, indent));
            }
        }
        // Comment lines that belong to no entry stay at the end of the sequence, where they were.
        if (!items.isEmpty()) {
            int tailStart = textEnd(items.size() - 1, sequenceEnd);
            out.addAll(lines.subList(tailStart, sequenceEnd));
        }
        out.addAll(lines.subList(sequenceEnd, lines.size()));
        // A file that ends with a line break has an empty last element in "lines", and joining puts that
        // break back. Nothing has to be appended.
        return String.join(eol, out);
    }

    private int firstItemLine() {
        return items.isEmpty() ? defaultsKeyLine + 1 : items.get(0).startLine();
    }

    /**
     * First line after the text of the given item. The text of an item runs up to the line before the next
     * item starts, except for the comment lines directly above the next item whose indentation is not deeper
     * than that item: they describe the next item and belong to it. A comment block that is indented deeper
     * than the next item describes a field missing from the previous item and stays with the previous item.
     * After the last item the same rule separates the item from the comments that close the sequence.
     *
     * @param index the index of the item whose text ends
     * @param sequenceEnd the line after the last item of the sequence
     * @return the first line after the text of the item
     */
    private int textEnd(int index, int sequenceEnd) {
        int end = index + 1 < items.size() ? items.get(index + 1).startLine() : sequenceEnd;
        int limit = index + 1 < items.size() ? items.get(index + 1).dashColumn() : items.get(index).dashColumn();
        while (end - 1 > items.get(index).startLine() && isComment(lines.get(end - 1))
            && indentOf(lines.get(end - 1)) <= limit) {
            end--;
        }
        return end;
    }

    private static int indentOf(String line) {
        int column = 0;
        while (column < line.length() && line.charAt(column) == ' ') {
            column++;
        }
        return column;
    }

    /**
     * First line after the defaults sequence. The parser's end mark of the sequence sits on the line of the
     * key that follows it, and the comment lines above that key describe that key, not the sequence. So the
     * sequence ends before those comment lines: walk back over comment lines whose indentation is not deeper
     * than the following key, and over the blank lines between them and the key.
     *
     * @return the first line after the defaults sequence
     */
    private int defaultsEndLine() {
        int end = defaults.getEndMark().getLine();
        if (end >= lines.size()) {
            return lines.size();
        }
        // The end mark may sit on a line that is itself a comment (the comment block above the next key).
        int keyLine = end;
        while (keyLine + 1 < lines.size() && isComment(lines.get(keyLine))) {
            keyLine++;
        }
        int keyIndent = keyLine < lines.size() ? indentOf(lines.get(keyLine)) : defaultsIndent;
        while (keyLine - 1 > defaultsKeyLine) {
            String above = lines.get(keyLine - 1);
            if (above.isBlank() || (isComment(above) && indentOf(above) <= keyIndent)) {
                keyLine--;
            } else {
                break;
            }
        }
        return keyLine;
    }

    private static boolean isComment(String line) {
        return line.stripLeading().startsWith("#");
    }

    /**
     * Renders one scalar value the way it is written after {@code key:}. The rules live in
     * {@link YamlScalars#format(Object)}, which the {@code permissions} section editor shares.
     *
     * @param value the value that is rendered
     * @return the value as it is written after {@code key:}
     */
    static String format(Object value) {
        return YamlScalars.format(value);
    }

    /**
     * Where the key of one field is written, or null when the field is not in the file.
     *
     * @param mapping the parsed mapping the field belongs to
     * @param key the field name
     * @return where the key of the field is written, or {@code null} when the field is not in the file
     */
    private FieldLine findField(MappingNode mapping, String key) {
        ScalarNode keyNode = keyOfOrNull(mapping, key);
        if (keyNode == null) {
            return null;
        }
        Mark mark = keyNode.getStartMark();
        int line = mark.getLine();
        String text = line < lines.size() ? lines.get(line) : "";
        int column = mark.getColumn();
        // The parser's mark must agree with the text: the key starts at that column on that line.
        boolean isAgrees = column + key.length() <= text.length() && text.startsWith(key, column)
            && (column == 0 || !isKeyChar(text.charAt(column - 1)));
        if (!isAgrees) {
            throw new ConfigWriteException("cannot locate the line of field " + key + " in config.yaml");
        }
        return new FieldLine(line, column);
    }

    /** One key of a mapping and the line and column where it starts. */
    private record FieldLine(int line, int column) {
    }

    private static boolean isKeyChar(char c) {
        return !Character.isWhitespace(c) && c != '-' && c != ':';
    }

    private static ScalarNode keyOfOrNull(MappingNode mapping, String key) {
        for (NodeTuple tuple : mapping.getValue()) {
            if (key.equals(scalar(tuple.getKeyNode())) && tuple.getKeyNode() instanceof ScalarNode scalar) {
                return scalar;
            }
        }
        return null;
    }

    /**
     * Builds the text for a file that has no {@code models.defaults} yet. The entries are added under a new
     * {@code defaults:} key, either inside the existing {@code models} mapping or, when there is none, in a
     * new {@code models:} block at the end of the file. Existing lines are copied as they are.
     *
     * @param entries the entries that are added under the new {@code defaults:} key
     * @return the text of the file with the defaults section
     */
    private String appendDefaultsSection(List<ConfigFileWriter.Entry> entries) {
        List<String> fresh = new ArrayList<>();
        for (ConfigFileWriter.Entry entry : entries) {
            fresh.addAll(generate(entry, 4));
        }
        List<String> out = new ArrayList<>();
        if (models != null) {
            // The models mapping exists and is written in block style: "defaults:" goes after its last
            // data line, at the indentation of its other keys.
            if (models.getValue().isEmpty()) {
                throw new ConfigWriteException("models is written in flow style and cannot take a defaults key");
            }
            int indent = models.getValue().get(0).getKeyNode().getStartMark().getColumn();
            int last = lastDataLine(models);
            out.addAll(lines.subList(0, last + 1));
            out.add(" ".repeat(indent) + "defaults:");
            out.addAll(fresh);
            out.addAll(lines.subList(last + 1, lines.size()));
            return String.join(eol, out);
        }
        // No models key at all: a models block goes at the end of the file.
        out.addAll(lines);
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
        out.add("models:");
        out.add("  defaults:");
        out.addAll(fresh);
        return String.join(eol, out) + eol;
    }

    /**
     * Rewrites one existing entry in place. The lines of the fields that are edited change; every other
     * line of the entry, comments included, is copied as it is.
     *
     * @param item the entry and where its text starts
     * @param entry the merged values
     * @param end first line after the entry's text
     * @return the lines of the rewritten entry
     */
    private List<String> editInPlace(Item item, ConfigFileWriter.Entry entry, int end) {
        Map<Integer, String> replaced = new HashMap<>();
        Set<Integer> removed = new HashSet<>();
        Map<Integer, List<String>> inserted = new HashMap<>();
        Map<String, MappingNode> mappings = new HashMap<>();
        mappings.put("", item.node());
        mappings.put(KEY_CLIENT, mappingOf(item.node(), KEY_CLIENT, entry.client()));
        mappings.put(KEY_REQUEST, mappingOf(item.node(), KEY_REQUEST, entry.request()));

        for (Map.Entry<String, MappingNode> owner : mappings.entrySet()) {
            Map<String, Object> fields = owner.getKey().equals(KEY_CLIENT) ? entry.client()
                : owner.getKey().equals(KEY_REQUEST) ? entry.request() : topLevel(entry);
            if (fields == null) {
                continue;
            }
            applyFields(owner.getValue(), fields, owner.getKey(), replaced, removed, inserted);
        }
        List<String> out = new ArrayList<>(end - item.startLine());
        for (int line = item.startLine(); line < end; line++) {
            if (removed.contains(line)) {
                continue;
            }
            out.add(replaced.containsKey(line) ? replaced.get(line) : lines.get(line));
            if (inserted.containsKey(line)) {
                out.addAll(inserted.get(line));
            }
        }
        return out;
    }

    /**
     * The fields written directly on the entry: is_default, alias and model_id.
     *
     * @param entry the entry whose top-level fields are written
     * @return the fields written directly on the entry
     */
    private static Map<String, Object> topLevel(ConfigFileWriter.Entry entry) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("is_default", entry.isDefault());
        fields.put("alias", entry.alias());
        fields.put("model_id", entry.modelId());
        return fields;
    }

    private static MappingNode mappingOf(MappingNode entry, String key, Map<String, Object> fields) {
        Node node = value(entry, key);
        if (node == null) {
            return null;
        }
        if (!(node instanceof MappingNode mapping)) {
            throw new ConfigWriteException(key + " in a models.defaults entry must be a mapping");
        }
        return mapping;
    }

    private void applyFields(MappingNode mapping, Map<String, Object> fields, String owner,
        Map<Integer, String> replaced, Set<Integer> removed, Map<Integer, List<String>> inserted) {
        if (mapping == null) {
            return;
        }
        Map<String, Object> missing = new LinkedHashMap<>();
        for (Map.Entry<String, Object> field : fields.entrySet()) {
            Object value = field.getValue();
            if (value == ConfigFileWriter.UNCHANGED) {
                continue;
            }
            FieldLine where = findField(mapping, field.getKey());
            if (where == null) {
                if (value != null) {
                    missing.put(field.getKey(), value);
                }
                continue;
            }
            String text = lines.get(where.line());
            int indent = indentOf(text);
            if (value == null) {
                removed.add(where.line());
                // The comment lines directly above the field, at the same indentation, describe it.
                for (int above = where.line() - 1; above >= 0 && isComment(lines.get(above))
                    && indentOf(lines.get(above)) == indent; above--) {
                    removed.add(above);
                }
                continue;
            }
            replaced.put(where.line(),
                    withValue(text, where.column(), field.getKey(), scalarValue(owner, field.getKey(), value)));
        }
        addMissingFields(mapping, owner, missing, inserted, replaced);
    }

    /**
     * Checks that a value can be written as a YAML scalar, as the edit works on single lines only.
     *
     * @param owner the name of the mapping the key belongs to
     * @param key the name of the field
     * @param value the value that is checked
     * @return the value that can be written as a YAML scalar
     */
    private static Object scalarValue(String owner, String key, Object value) {
        if (value instanceof Number || value instanceof Boolean || value instanceof String) {
            return value;
        }
        throw new ConfigWriteException(
                "unsupported value type for " + owner + "." + key + ": " + value.getClass().getName());
    }

    /**
     * Replaces the value of a key that sits on its own line. The key and a trailing comment on the same
     * line stay as they are.
     *
     * @param text the line that carries the key
     * @param column the column the key starts at
     * @param key the key whose value is replaced
     * @param value the value that is written
     * @return the line with the value replaced
     */
    private String withValue(String text, int column, String key, Object value) {
        int afterKey = column + key.length();
        int colon = text.indexOf(':', afterKey);
        if (colon < 0 || !text.substring(afterKey, colon).isBlank()) {
            throw new ConfigWriteException("cannot find the value of field " + key + " in config.yaml");
        }
        String comment = trailingComment(text, colon + 1);
        String prefix = text.substring(0, colon + 1);
        return prefix + " " + format(value) + comment;
    }

    /**
     * The trailing comment of a line together with the whitespace before it, or an empty string.
     *
     * @param text the line whose trailing comment is read
     * @param from the column the search for the comment starts at
     * @return the trailing comment of the line together with the whitespace before it, or an empty string
     */
    private static String trailingComment(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            if (text.charAt(i) == '#' && (i == from || text.charAt(i - 1) == ' ' || text.charAt(i - 1) == '\t')) {
                int start = i;
                while (start > from && (text.charAt(start - 1) == ' ' || text.charAt(start - 1) == '\t')) {
                    start--;
                }
                return text.substring(start);
            }
        }
        return "";
    }

    /**
     * Adds fields that the mapping does not have yet. Each goes on a new line after the last data line
     * of the mapping, at the indentation of the mapping's other keys.
     *
     * @param mapping the mapping the fields are added to
     * @param owner the name of the mapping
     * @param missing the fields that the mapping does not have yet
     * @param inserted receives the new lines, by the line they are inserted after
     * @param replaced receives the lines that replace an existing line, by line
     */
    private void addMissingFields(MappingNode mapping, String owner, Map<String, Object> missing,
        Map<Integer, List<String>> inserted, Map<Integer, String> replaced) {
        if (missing.isEmpty()) {
            return;
        }
        if (mapping.getFlowStyle() == DumperOptions.FlowStyle.FLOW || mapping.getValue().isEmpty()) {
            rewriteFlowMapping(mapping, owner, missing, inserted, replaced);
            return;
        }
        int indent = mapping.getValue().get(0).getKeyNode().getStartMark().getColumn();
        List<String> fresh = new ArrayList<>(missing.size());
        for (Map.Entry<String, Object> field : missing.entrySet()) {
            fresh.add(" ".repeat(indent) + field.getKey() + ": "
                + format(scalarValue(owner, field.getKey(), field.getValue())));
        }
        inserted.computeIfAbsent(lastDataLine(mapping), line -> new ArrayList<>()).addAll(fresh);
    }

    /**
     * Last line of the mapping that carries data, not counting the comment lines inside it.
     *
     * @param mapping the mapping whose last data line is found
     * @return the last line of the mapping that carries data
     */
    private int lastDataLine(MappingNode mapping) {
        int last = -1;
        for (NodeTuple tuple : mapping.getValue()) {
            last = Math.max(last, dataEndLine(tuple.getValueNode()));
        }
        return last;
    }

    /**
     * Last line on which the node's own data sits, ignoring the lines of nested nodes.
     *
     * @param node the node whose data is looked for
     * @return the last line on which the node's own data sits
     */
    private int dataEndLine(Node node) {
        if (node instanceof MappingNode inner && !inner.getValue().isEmpty()) {
            return lastDataLine(inner);
        }
        if (node instanceof SequenceNode inner && !inner.getValue().isEmpty()) {
            int last = node.getStartMark().getLine();
            for (Node element : inner.getValue()) {
                last = Math.max(last, dataEndLine(element));
            }
            return last;
        }
        // A scalar, or an empty collection written as "{}" or "[]": its data sits on the line where it starts.
        // A block scalar can run over several lines, so its end mark is used when it is on a later line.
        int end = node.getEndMark().getLine();
        return node.getStartMark().getLine() == end ? end : end - 1;
    }

    /**
     * Adds fields to a mapping that is written in flow style, such as {@code model_config_obj: {}}. That
     * line cannot hold a field, so the key's line is turned into block style and the fields follow on
     * new lines. This is only allowed while the comment lines that follow the key are indented deeper
     * than the key, and while {@code context_window} is among the fields: it becomes the first field and
     * the comment lines then read as its description. In every other case the edit is ambiguous and
     * is refused.
     *
     * @param mapping the mapping that is written in flow style
     * @param owner the name of the flow mapping
     * @param missing the fields that the mapping does not have yet
     * @param inserted receives the new lines, by the line they are inserted after
     * @param replaced receives the lines that replace an existing line, by line
     */
    private void rewriteFlowMapping(MappingNode mapping, String owner, Map<String, Object> missing,
        Map<Integer, List<String>> inserted, Map<Integer, String> replaced) {
        FieldLine keyLine = flowKeyLine(mapping);
        int keyIndent = keyLine.column();
        boolean isFollowedByDeeperComment = keyLine.line() + 1 < lines.size()
                && isComment(lines.get(keyLine.line() + 1))
            && indentOf(lines.get(keyLine.line() + 1)) > keyIndent;
        if (!missing.containsKey("context_window") || !isFollowedByDeeperComment) {
            throw new ConfigWriteException(owner + " is written in flow style and cannot take the new field");
        }
        // context_window first, so that the comment lines below describe it.
        Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("context_window", missing.get("context_window"));
        for (Map.Entry<String, Object> field : missing.entrySet()) {
            ordered.putIfAbsent(field.getKey(), field.getValue());
        }
        String text = lines.get(keyLine.line());
        String comment = trailingComment(text, keyLine.column() + owner.length());
        replaced.put(keyLine.line(), text.substring(0, keyLine.column()) + owner + ":" + comment);
        List<String> fresh = new ArrayList<>(ordered.size());
        for (Map.Entry<String, Object> field : ordered.entrySet()) {
            fresh.add(" ".repeat(keyIndent + 2) + field.getKey() + ": "
                + format(scalarValue(owner, field.getKey(), field.getValue())));
        }
        inserted.put(keyLine.line(), fresh);
    }

    /**
     * The line and column of the key of a mapping that is written on the key's line.
     *
     * @param mapping the mapping whose key line is looked for
     * @return the line and column of the key of the mapping
     */
    private FieldLine flowKeyLine(MappingNode mapping) {
        // The parser's mark sits on the "{"; the key is the word before the ":" in front of it.
        int line = mapping.getStartMark().getLine();
        String text = lines.get(line);
        int colon = text.lastIndexOf(':', mapping.getStartMark().getColumn());
        if (colon < 0) {
            throw new ConfigWriteException("cannot locate the key of a flow-style mapping in config.yaml");
        }
        int keyStart = colon;
        while (keyStart > 0 && !Character.isWhitespace(text.charAt(keyStart - 1))) {
            keyStart--;
        }
        return new FieldLine(line, keyStart);
    }

    /**
     * Builds the lines of a new entry. The two nested mappings are always written, even when they have no
     * field to carry, as the reference implementation does. {@code null} and {@link ConfigFileWriter#UNCHANGED}
     * both leave the field out: a new entry has nothing in the file to keep or to remove.
     * <p>A {@code model_id} is the first key of the entry, as in the default {@code config.yaml}; the dash of
     * the item then sits before it and {@code model_client_config} moves to the next line.
     *
     * @param entry the entry that is written
     * @param indent the number of columns the entry is indented by
     * @return the lines of the new entry
     */
    private List<String> generate(ConfigFileWriter.Entry entry, int indent) {
        List<String> client = fieldsOf(KEY_CLIENT, entry.client(), indent + 4);
        List<String> request = fieldsOf(KEY_REQUEST, entry.request(), indent + 4);
        List<String> out = new ArrayList<>(client.size() + request.size() + 5);
        String pad = " ".repeat(indent);
        String inner = " ".repeat(indent + 2);
        Object modelId = entry.modelId();
        if (modelId != null && modelId != ConfigFileWriter.UNCHANGED) {
            out.add(pad + "- model_id: " + format(modelId));
            // A mapping without fields is written in flow style on the key's line, so the key keeps a value.
            out.add(inner + (client.isEmpty() ? KEY_CLIENT + ": {}" : KEY_CLIENT + ":"));
        } else {
            out.add(pad + (client.isEmpty() ? "- " + KEY_CLIENT + ": {}" : "- " + KEY_CLIENT + ":"));
        }
        out.addAll(client);
        out.add(inner + (request.isEmpty() ? KEY_REQUEST + ": {}" : KEY_REQUEST + ":"));
        out.addAll(request);
        Object isDefault = entry.isDefault();
        out.add(inner + "is_default: "
            + format(isDefault == null || isDefault == ConfigFileWriter.UNCHANGED ? Boolean.FALSE : isDefault));
        if (entry.alias() != null && entry.alias() != ConfigFileWriter.UNCHANGED) {
            out.add(inner + "alias: " + format(entry.alias()));
        }
        return out;
    }

    /**
     * Renders the fields that have a value, in the order the map is iterated in.
     *
     * @param mapping the name of the nested mapping the fields belong to
     * @param fields the fields that are rendered
     * @param indent the number of columns the fields are indented by
     * @return the rendered lines of the fields that have a value
     */
    private static List<String> fieldsOf(String mapping, Map<String, Object> fields, int indent) {
        List<String> out = new ArrayList<>();
        if (fields == null) {
            return out;
        }
        String pad = " ".repeat(indent);
        for (Map.Entry<String, Object> field : fields.entrySet()) {
            Object value = field.getValue();
            if (value == null || value == ConfigFileWriter.UNCHANGED) {
                continue;
            }
            if (!(value instanceof Number || value instanceof Boolean || value instanceof String)) {
                throw new ConfigWriteException("unsupported value type for " + mapping + "." + field.getKey()
                    + ": " + value.getClass().getName());
            }
            out.add(pad + field.getKey() + ": " + format(value));
        }
        return out;
    }

    /**
     * Parses the text, locates models.defaults and rejects the shapes the design lists as unsafe.
     */
    private void locate() {
        Node root;
        try {
            root = new Yaml(new LoaderOptions().setProcessComments(true))
                    .compose(new StringReader(String.join(eol, lines)));
        } catch (RuntimeException error) {
            throw new ConfigWriteException("config.yaml is not valid YAML: " + error.getMessage());
        }
        if (root == null) {
            // An empty file, or one made of comments only.
            return;
        }
        if (!(root instanceof MappingNode mapping)) {
            throw new ConfigWriteException("config.yaml is not a YAML mapping");
        }
        Node modelsNode = value(mapping, KEY_MODELS);
        if (modelsNode == null) {
            return;
        }
        if (!(modelsNode instanceof MappingNode models)) {
            throw new ConfigWriteException("models must be a mapping");
        }
        this.models = models;
        Node defaultsNode = value(models, KEY_DEFAULTS);
        if (defaultsNode == null) {
            return;
        }
        if (!(defaultsNode instanceof SequenceNode sequence)) {
            throw new ConfigWriteException("models.defaults must be a sequence");
        }
        this.defaults = sequence;
        rejectAnchors(sequence);
        if (sequence.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
            throw new ConfigWriteException("models.defaults is written in flow style");
        }
        defaultsKeyLine = keyOf(models, KEY_DEFAULTS).getStartMark().getLine();
        defaultsIndent = keyOf(models, KEY_DEFAULTS).getStartMark().getColumn();
        for (Node node : sequence.getValue()) {
            if (!(node instanceof MappingNode entry)) {
                throw new ConfigWriteException("every entry of models.defaults must be a mapping");
            }
            rejectAnchors(entry);
            rejectDuplicateKeys(entry);
            int startLine = entry.getStartMark().getLine();
            items.add(new Item(startLine, dashColumn(startLine), entry));
        }
        if (!items.isEmpty()) {
            itemIndent = items.get(0).dashColumn();
        }
    }

    /**
     * Column of the "-" that opens the item on the given line; the item's first key follows it.
     *
     * @param line the line that opens the item
     * @return the column of the {@code -} that opens the item
     */
    private int dashColumn(int line) {
        String text = lines.get(line);
        return text.indexOf('-');
    }

    private static Node value(MappingNode mapping, String key) {
        for (NodeTuple tuple : mapping.getValue()) {
            if (key.equals(scalar(tuple.getKeyNode()))) {
                return tuple.getValueNode();
            }
        }
        return null;
    }

    private static ScalarNode keyOf(MappingNode mapping, String key) {
        for (NodeTuple tuple : mapping.getValue()) {
            if (key.equals(scalar(tuple.getKeyNode()))) {
                return (ScalarNode) tuple.getKeyNode();
            }
        }
        throw new IllegalStateException("key not found: " + key);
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

    private static void rejectDuplicateKeys(MappingNode mapping) {
        Set<String> seen = new HashSet<>();
        for (NodeTuple tuple : mapping.getValue()) {
            String key = scalar(tuple.getKeyNode());
            if (tuple.getKeyNode() instanceof ScalarNode && !seen.add(key)) {
                throw new ConfigWriteException("duplicate key in a models.defaults entry: " + key);
            }
        }
    }
}
