/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reads the YAML front matter of a {@code SKILL.md} and makes it readable for agent-core.
 *
 * <p>agent-core's {@code SkillUseRail} does not parse YAML: it splits every line at the first colon, removes one
 * quote at each end and keeps the last value of a key, also of a nested one. A folded description then reaches the
 * model as {@code >-}, and a comment after the name becomes part of the name, which the disable filter compares.
 * {@link #readableForAgentCore(String)} rewrites the name and the description of such a file so that YAML and
 * agent-core read the same values.
 *
 * @since 2026-12-23
 */
final class SkillFrontMatter {
    private static final String FENCE = "---";
    private static final String NAME = "name";
    private static final String DESCRIPTION = "description";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PLAIN_KEY = Pattern.compile("[A-Za-z0-9_.-]+");

    // U+0085, U+2028 and U+2029 end a line in YAML 1.1 as well.
    private static final Pattern LINE_BREAKS = Pattern.compile("[\\p{Cntrl}\\u0085\\u2028\\u2029]+");
    private static final Pattern OUTER_QUOTES = Pattern.compile("^['\"]|['\"]$");

    private SkillFrontMatter() {
    }

    /**
     * Parses and validates the text of a {@code SKILL.md}.
     *
     * @param text the file content
     * @return the manifest
     * @throws SkillPackageException when the front matter is missing or invalid
     */
    static SkillManifest parse(String text) {
        Sections sections = split(text);
        Map<String, Object> values = yaml(sections.front());
        String name = required(values, NAME, "invalidMetadataName");
        String description = required(values, DESCRIPTION, "invalidMetadataDescription");
        return manifest(name, description, values, sections);
    }

    /**
     * Parses the text of a {@code SKILL.md} that need not describe the skill.
     *
     * @param text the file content
     * @return the manifest, with an empty description when the front matter has none
     * @throws SkillPackageException when the front matter is missing or invalid otherwise
     */
    static SkillManifest parsePublished(String text) {
        Sections sections = split(text);
        Map<String, Object> values = yaml(sections.front());
        String name = required(values, NAME, "invalidMetadataName");
        String description = values.get(DESCRIPTION) instanceof String value ? value.strip() : "";
        return manifest(name, description, values, sections);
    }

    private static SkillManifest manifest(String name, String description, Map<String, Object> values,
            Sections sections) {
        SkillPackages.validateName(name);
        return new SkillManifest(name, description, Collections.unmodifiableMap(values), sections.body());
    }

    /**
     * Rewrites the front matter where agent-core would read another name or description than YAML does.
     *
     * <p>A rewritten front matter has every entry on one line and no comments. Everything after it stays as it is.
     *
     * @param text the content of a valid {@code SKILL.md}
     * @return the same text, or the rewritten one
     * @throws SkillPackageException when the front matter is invalid or cannot be expressed in one line per value
     */
    static String readableForAgentCore(String text) {
        SkillManifest manifest = parse(text);
        String description = LINE_BREAKS.splitAsStream(manifest.description()).map(String::strip)
                .filter(line -> !line.isEmpty()).collect(Collectors.joining(" "));
        Map<String, String> seen = agentCoreView(text);
        OneLine nameLine = OneLine.of(NAME, manifest.name());
        OneLine descriptionLine = OneLine.of(DESCRIPTION, description);
        if (manifest.name().equals(seen.get(NAME)) && (description.equals(seen.get(DESCRIPTION))
                || descriptionLine.seen().equals(seen.get(DESCRIPTION)))) {
            return text;
        }
        Sections sections = split(text);
        Map<String, Object> wanted = new LinkedHashMap<>(manifest.frontMatter());
        wanted.put(NAME, manifest.name());
        wanted.put(DESCRIPTION, description);
        String front = everyEntryOnOneLine(sections, wanted,
                Map.of(NAME, nameLine.text(), DESCRIPTION, descriptionLine.text()));
        String rewritten = sections.opening() + front + sections.closing() + sections.remainder();
        Map<String, String> seenNow = agentCoreView(rewritten);
        // Unusual values, for example with a line separator of Unicode, do not survive the rewriting.
        if (!manifest.name().equals(seenNow.get(NAME)) || !descriptionLine.seen().equals(seenNow.get(DESCRIPTION))
                || !wanted.equals(yaml(front))) {
            throw SkillPackageErrors.invalidMetadata("write name and description on one line each");
        }
        return rewritten;
    }

    /**
     * Reads front matter without the rules for a skill, for example that of {@code skill_display.md}.
     *
     * @param text the file content
     * @return the entries
     * @throws SkillPackageException when the front matter is missing or no YAML mapping
     */
    static Map<String, Object> entries(String text) {
        return yaml(split(text).front());
    }

    /**
     * What {@code SkillUseRail.parseSkillFrontMatter} of agent-core reads. That method is private, so its rules are
     * repeated here; a test compares the result with the real rail.
     *
     * @param text the file content
     * @return the values by key, empty without a front matter
     */
    static Map<String, String> agentCoreView(String text) {
        Map<String, String> values = new HashMap<>();
        List<String> lines = text.lines().toList();
        int end = 1;
        while (end < lines.size() && !FENCE.equals(lines.get(end).trim())) {
            end++;
        }
        if (text.startsWith(FENCE) && end < lines.size()) {
            for (String line : lines.subList(1, end)) {
                int separator = line.indexOf(':');
                if (separator > 0) {
                    values.put(line.substring(0, separator).strip(),
                            withoutOuterQuotes(line.substring(separator + 1).strip()));
                }
            }
        }
        return values;
    }

    private static String required(Map<String, Object> values, String key, String detailKey) {
        if (values.get(key) instanceof String value && !value.isBlank()) {
            return value.strip();
        }
        throw SkillPackageErrors.frontMatter("SKILL.md front matter must contain a non-empty string " + key + ".",
                detailKey);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> yaml(String front) {
        Object value;
        try {
            value = front.isBlank() ? "" : YAML.readValue(front, Object.class);
        } catch (JsonProcessingException error) {
            // The parser message quotes the document; the line is enough to find the mistake. One line is the fence.
            String line = error.getLocation() == null ? "" : " (line " + (error.getLocation().getLineNr() + 1) + ")";
            throw SkillPackageErrors.causedBy(SkillPackageErrors.frontMatter("SKILL.md front matter is not valid YAML"
                    + line + ". Quote values that contain ': ' or ' #'.", "frontmatterInvalidYaml"), error);
        }
        if (!(value instanceof Map<?, ?>)) {
            throw SkillPackageErrors.frontMatter("SKILL.md front matter must be a YAML mapping.",
                    "frontmatterNotObject");
        }
        return new LinkedHashMap<>((Map<String, Object>) value);
    }

    private static Sections split(String text) {
        List<String> lines = linesWithBreaks(text);
        int start = 0;
        while (start < lines.size() && lines.get(start).isBlank()) {
            start++;
        }
        if (start < lines.size() && isFence(lines.get(start))) {
            for (int end = start + 1; end < lines.size(); end++) {
                if (isFence(lines.get(end))) {
                    return new Sections(lines.get(start), String.join("", lines.subList(start + 1, end)),
                            lines.get(end), String.join("", lines.subList(end + 1, lines.size())));
                }
            }
        }
        throw SkillPackageErrors.frontMatter("SKILL.md must start with a front matter between two lines of ---.",
                "frontmatterMissingHeader");
    }

    private static boolean isFence(String line) {
        return FENCE.equals(line.stripTrailing());
    }

    private static List<String> linesWithBreaks(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            boolean isPairStart = character == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n';
            if (character == '\n' || character == '\r' && !isPairStart) {
                lines.add(text.substring(start, index + 1));
                start = index + 1;
            }
        }
        if (start < text.length()) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    /**
     * JSON is valid YAML, so every value fits on one line whatever its structure.
     *
     * @param sections the parts of the file, which provide the line break of the entries
     * @param values the value of every entry
     * @param replacements the complete line of an entry, by key, when it is written in place of the generated one
     * @return the entries as one line each
     */
    private static String everyEntryOnOneLine(Sections sections, Map<String, Object> values,
            Map<String, String> replacements) {
        StringBuilder result = new StringBuilder();
        values.forEach((key, value) -> {
            String line = replacements.get(key);
            if (line == null) {
                line = (PLAIN_KEY.matcher(key).matches() ? key : json(key)) + ": " + json(value);
            }
            result.append(line).append(sections.lineBreak());
        });
        return result.toString();
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw SkillPackageErrors.causedBy(
                    SkillPackageErrors.invalidMetadata("a front matter value cannot be written"), error);
        }
    }

    /** The parts of the file; every line keeps its line break. */
    private record Sections(String opening, String front, String closing, String remainder) {
        String body() {
            return remainder.strip();
        }

        String lineBreak() {
            return opening.substring(opening.stripTrailing().length()).endsWith("\r\n") ? "\r\n" : "\n";
        }
    }

    /** One {@code key: value} line and what agent-core makes of the value. */
    private record OneLine(String text, String seen) {
        static OneLine of(String key, String value) {
            String written;
            if (!value.contains("\"") && !value.contains("\\")) {
                written = '"' + value + '"';
            } else if (!value.contains("'")) {
                written = "'" + value + "'";
            } else if (isPlainScalar(value)) {
                written = value;
            } else {
                // Both kinds of quotes and a character that needs quoting: agent-core shows the doubled quote.
                written = "'" + value.replace("'", "''") + "'";
            }
            return new OneLine(key + ": " + written, withoutOuterQuotes(written));
        }

        private static boolean isPlainScalar(String value) {
            try {
                return withoutOuterQuotes(value).equals(value)
                        && Map.of("value", value).equals(yaml("value: " + value));
            } catch (SkillPackageException notPlain) {
                return false;
            }
        }
    }

    private static String withoutOuterQuotes(String value) {
        return OUTER_QUOTES.matcher(value).replaceAll("");
    }
}
