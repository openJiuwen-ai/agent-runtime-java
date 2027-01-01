/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Line-level edit of {@code memory.builtin.jiuwen.portal.enabled} in {@code config.yaml}.
 *
 * <p>The file is parsed with SnakeYAML to locate the path, then only the affected line or the missing
 * nested mapping lines are changed. Every other line, including comments and unrelated sections, is
 * preserved byte for byte. This is deliberately narrower than a full YAML round trip, because the
 * personal-edition {@code config.yaml} carries hundreds of comments that must survive a settings save.
 */
final class MemoryPortalConfigWriter {
    private static final List<String> PATH =
            List.of("memory", "builtin", "jiuwen", "portal", "enabled");

    private final String eol;
    private final List<String> lines;

    private MemoryPortalConfigWriter(String text) {
        this.eol = text.contains("\r\n") ? "\r\n" : "\n";
        this.lines = List.of(text.split("\r?\n", -1));
    }

    /**
     * Returns the config text with the memory Portal switch set to {@code enabled}.
     *
     * @param text current content of {@code config.yaml}
     * @param isEnabled desired switch value
     * @return the updated content
     */
    static String replace(String text, boolean isEnabled) {
        return new MemoryPortalConfigWriter(text).apply(isEnabled);
    }

    /**
     * Returns the config text with {@code setup_guide.enabled} set to {@code enabled}.
     *
     * @param text current content of {@code config.yaml}
     * @param isEnabled desired switch value
     * @return the updated content
     */
    static String replaceSetupGuide(String text, boolean isEnabled) {
        return new MemoryPortalConfigWriter(text).applySetupGuide(isEnabled);
    }

    private String apply(boolean isEnabled) {
        Node root = compose();
        if (root == null) {
            return appendPathAtEnd(0, isEnabled);
        }
        if (!(root instanceof MappingNode current)) {
            throw new ConfigWriteException("config.yaml is not a YAML mapping");
        }
        return applyPath(current, PATH, isEnabled);
    }

    private String applySetupGuide(boolean isEnabled) {
        Node root = compose();
        if (root == null) {
            return appendPathAtEnd(List.of("setup_guide", "enabled"), 0, isEnabled);
        }
        if (!(root instanceof MappingNode current)) {
            throw new ConfigWriteException("config.yaml is not a YAML mapping");
        }
        return applyPath(current, List.of("setup_guide", "enabled"), isEnabled);
    }

    private Node compose() {
        Node root;
        try {
            root = new Yaml(new LoaderOptions().setProcessComments(true))
                    .compose(new StringReader(String.join(eol, lines)));
        } catch (YAMLException error) {
            throw new ConfigWriteException("config.yaml is not valid YAML: " + error.getMessage());
        }
        return root;
    }

    private String applyPath(MappingNode current, List<String> path, boolean isEnabled) {
        MappingNode mapping = current;
        for (int depth = 0; depth < path.size() - 1; depth++) {
            String key = path.get(depth);
            Optional<ScalarNode> keyNode = keyOf(mapping, key);
            if (keyNode.isEmpty()) {
                return appendPathAfterMapping(mapping, path, depth, isEnabled);
            }
            Optional<Node> child = valueOf(mapping, key);
            if (child.isEmpty() || !(child.get() instanceof MappingNode next)) {
                throw new ConfigWriteException("memory Portal config path is not a mapping at " + key);
            }
            if (next.getValue().isEmpty()) {
                return replaceKeyWithSubtree(keyNode.get(), path, depth + 1, isEnabled);
            }
            if (next.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
                throw new ConfigWriteException("memory Portal config path uses flow style at " + key);
            }
            mapping = next;
        }

        Optional<ScalarNode> enabledKey = keyOf(mapping, "enabled");
        if (enabledKey.isPresent()) {
            return replaceValue(enabledKey.get(), isEnabled);
        }
        int indent = mappingIndent(mapping);
        return insertLines(lastDataLine(mapping) + 1, List.of(" ".repeat(indent) + "enabled: " + isEnabled));
    }

    private String replaceValue(ScalarNode keyNode, boolean isEnabled) {
        Mark mark = keyNode.getStartMark();
        int line = mark.getLine();
        int column = mark.getColumn();
        String original = lines.get(line);
        int colon = original.indexOf(':', column + keyNode.getValue().length());
        if (colon < 0) {
            throw new ConfigWriteException("cannot locate enabled value in config.yaml");
        }
        int afterColon = colon + 1;
        int comment = trailingCommentIndex(original, afterColon);
        String prefix = original.substring(0, afterColon);
        String suffix = comment < 0 ? "" : " " + original.substring(comment);
        return replaceLines(line, line + 1, List.of(prefix + " " + isEnabled + suffix));
    }

    /**
     * Replaces a flow-style or empty parent key with a block that carries the remaining path.
     *
     * @param keyNode key node to replace
     * @param path complete configuration path
     * @param pathIndex index of the first missing segment
     * @param isEnabled desired switch value
     * @return updated configuration text
     * @return updated configuration text
     */
    private String replaceKeyWithSubtree(ScalarNode keyNode, List<String> path, int pathIndex,
                                         boolean isEnabled) {
        int line = keyNode.getStartMark().getLine();
        int column = keyNode.getStartMark().getColumn();
        String original = lines.get(line);
        int colon = original.indexOf(':', column + keyNode.getValue().length());
        if (colon < 0) {
            throw new ConfigWriteException("cannot locate key " + keyNode.getValue() + " in config.yaml");
        }
        int comment = trailingCommentIndex(original, colon + 1);
        String replaced = original.substring(0, colon + 1)
                + (comment < 0 ? "" : " " + original.substring(comment));
        List<String> replacement = new ArrayList<>();
        replacement.add(replaced);
        replacement.addAll(pathLines(column + 2, path, pathIndex, isEnabled));
        return replaceLines(line, line + 1, replacement);
    }

    /**
     * Appends the missing part of the path after an existing mapping.
     *
     * @param mapping existing parent mapping
     * @param path complete configuration path
     * @param pathIndex index of the first missing segment
     * @param isEnabled desired switch value
     * @return updated configuration text
     * @return updated configuration text
     */
    private String appendPathAfterMapping(MappingNode mapping, List<String> path, int pathIndex,
                                          boolean isEnabled) {
        int insertAt = lastDataLine(mapping) + 1;
        int indent = mappingIndent(mapping);
        return insertLines(insertAt, pathLines(indent, path, pathIndex, isEnabled));
    }

    private String appendPathAtEnd(int pathIndex, boolean isEnabled) {
        return appendPathAtEnd(PATH, pathIndex, isEnabled);
    }

    private String appendPathAtEnd(List<String> path, int pathIndex, boolean isEnabled) {
        List<String> out = new ArrayList<>(lines);
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) {
            out.remove(out.size() - 1);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) {
            out.remove(out.size() - 1);
        }
        if (!out.isEmpty()) {
            out.add("");
        }
        out.addAll(pathLines(0, path, pathIndex, isEnabled));
        return String.join(eol, out) + eol;
    }

    private static List<String> pathLines(int baseIndent, List<String> path, int pathIndex,
                                          boolean isEnabled) {
        List<String> result = new ArrayList<>();
        for (int i = pathIndex; i < path.size() - 1; i++) {
            result.add(" ".repeat(baseIndent + (i - pathIndex) * 2) + path.get(i) + ":");
        }
        int leafIndent = baseIndent + (path.size() - 1 - pathIndex) * 2;
        result.add(" ".repeat(leafIndent) + "enabled: " + isEnabled);
        return result;
    }

    private String insertLines(int line, List<String> added) {
        return replaceLines(line, line, added);
    }

    private String replaceLines(int start, int end, List<String> replacement) {
        List<String> out = new ArrayList<>(lines.size() + replacement.size());
        out.addAll(lines.subList(0, start));
        out.addAll(replacement);
        out.addAll(lines.subList(end, lines.size()));
        return String.join(eol, out);
    }

    private static int mappingIndent(MappingNode mapping) {
        return mapping.getValue().isEmpty() ? 0
                : mapping.getValue().get(0).getKeyNode().getStartMark().getColumn();
    }

    private static int lastDataLine(MappingNode mapping) {
        int last = mapping.getStartMark().getLine();
        for (NodeTuple tuple : mapping.getValue()) {
            last = Math.max(last, dataEndLine(tuple.getValueNode()));
        }
        return last;
    }

    private static int dataEndLine(Node node) {
        if (node instanceof MappingNode inner && !inner.getValue().isEmpty()) {
            return lastDataLine(inner);
        }
        int start = node.getStartMark().getLine();
        int end = node.getEndMark().getLine();
        return start == end ? end : end - 1;
    }

    private static int trailingCommentIndex(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            if (text.charAt(i) == '#' && (i == from || Character.isWhitespace(text.charAt(i - 1)))) {
                return i;
            }
        }
        return -1;
    }

    private static Optional<ScalarNode> keyOf(MappingNode mapping, String key) {
        for (NodeTuple tuple : mapping.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode scalar && key.equals(scalar.getValue())) {
                return Optional.of(scalar);
            }
        }
        return Optional.empty();
    }

    private static Optional<Node> valueOf(MappingNode mapping, String key) {
        for (NodeTuple tuple : mapping.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode scalar && key.equals(scalar.getValue())) {
                return Optional.of(tuple.getValueNode());
            }
        }
        return Optional.empty();
    }
}
