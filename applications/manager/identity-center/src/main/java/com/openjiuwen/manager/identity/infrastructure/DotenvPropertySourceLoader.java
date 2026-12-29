/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.env.PropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;

/**
 * Port of identity_center/infrastructure/config.py ({@code env_file=_resolve_env_files()}: the management-plane
 * {@code .env} file read by pydantic-settings through python-dotenv {@code dotenv_values}).
 *
 * <p>Registered as a Spring Boot {@link PropertySourceLoader} for the {@code [.dotenv]} extension hint used by
 * {@code spring.config.import} in {@code application.yml}, so the {@code .env} file is parsed with the python-dotenv
 * rules instead of the Java {@code .properties} rules: optional {@code export} prefix, single-quoted values (only
 * {@code \\} and {@code \'} are escapes), double-quoted values (escapes {@code \\ \' \" \a \b \f \n \r \t \v},
 * may span lines), unquoted values cut at a whitespace-prefixed {@code #} comment and right-stripped, lines without
 * {@code =} ignored, and POSIX interpolation {@code ${NAME}} / {@code ${NAME:-default}} resolved against the
 * earlier file values first and the process environment second ({@code override=True}). Keys are upper-cased because
 * pydantic-settings matches variable names case-insensitively. A literal {@code ${} that remains after
 * interpolation is escaped so the Spring placeholder resolver keeps it verbatim. Real environment variables keep
 * precedence over the file, as in pydantic-settings.
 *
 * <p>Source of the parsing rules: python-dotenv {@code dotenv/parser.py} and {@code dotenv/variables.py}
 * (https://github.com/theskumar/python-dotenv, code repository, version 1.2.x, unverified against a tagged release).
 *
 * @since 2026-12-18
 */
public class DotenvPropertySourceLoader implements PropertySourceLoader {
    /** File extension hint: {@code optional:file:.env[.dotenv]}. */
    public static final String EXTENSION = "dotenv";

    private static final Logger LOG = LoggerFactory.getLogger(DotenvPropertySourceLoader.class);

    private static final int FLAGS = Pattern.UNICODE_CHARACTER_CLASS;
    private static final Pattern MULTILINE_WHITESPACE = Pattern.compile("\\s*", FLAGS | Pattern.MULTILINE);
    private static final Pattern WHITESPACE = Pattern.compile("[^\\S\\r\\n]*", FLAGS);
    private static final Pattern EXPORT = Pattern.compile("(?:export[^\\S\\r\\n]+)?", FLAGS);
    private static final Pattern SINGLE_QUOTED_KEY = Pattern.compile("'([^']+)'", FLAGS);
    private static final Pattern UNQUOTED_KEY = Pattern.compile("([^=#\\s]+)", FLAGS);
    private static final Pattern EQUAL_SIGN = Pattern.compile("(=[^\\S\\r\\n]*)", FLAGS);
    private static final Pattern SINGLE_QUOTED_VALUE = Pattern.compile("'((?:\\\\.|[^'\\\\])*)'",
            FLAGS | Pattern.DOTALL);
    private static final Pattern DOUBLE_QUOTED_VALUE = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"",
            FLAGS | Pattern.DOTALL);
    private static final Pattern UNQUOTED_VALUE = Pattern.compile("([^\\r\\n]*)", FLAGS);
    private static final Pattern INLINE_COMMENT = Pattern.compile("\\s+#.*", FLAGS);
    private static final Pattern COMMENT = Pattern.compile("(?:[^\\S\\r\\n]*#[^\\r\\n]*)?", FLAGS);
    private static final Pattern END_OF_LINE = Pattern.compile("[^\\S\\r\\n]*(?:\\r\\n|\\n|\\r|$)", FLAGS);
    private static final Pattern REST_OF_LINE = Pattern.compile("[^\\r\\n]*(?:\\r|\\n|\\r\\n)?", FLAGS);
    private static final Pattern DOUBLE_QUOTE_ESCAPES = Pattern.compile("\\\\[\\\\'\"abfnrtv]");
    private static final Pattern SINGLE_QUOTE_ESCAPES = Pattern.compile("\\\\[\\\\']");
    private static final Pattern POSIX_VARIABLE = Pattern.compile("\\$\\{(?<name>[^}:]*)(?::-(?<default>[^}]*))?}");
    private static final String PLACEHOLDER_PREFIX = "${";

    @Override
    public String[] getFileExtensions() {
        return new String[] {EXTENSION};
    }

    @Override
    public List<PropertySource<?>> load(String name, Resource resource) throws IOException {
        String content;
        try (InputStream in = resource.getInputStream()) {
            content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, String> values = parse(content, System.getenv());
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (entry.getValue() != null) {
                properties.put(entry.getKey().toUpperCase(Locale.ROOT), escapePlaceholders(entry.getValue()));
            }
        }
        if (properties.isEmpty()) {
            return Collections.emptyList();
        }
        return List.of(new OriginTrackedMapPropertySource(name, Collections.unmodifiableMap(properties), true));
    }

    /**
     * Escapes every {@code ${} that a {@code }} follows, so the Spring placeholder resolver returns the value
     * verbatim (an unclosed {@code ${} is never treated as a placeholder and needs no escape).
     */
    private static String escapePlaceholders(String value) {
        StringBuilder out = new StringBuilder(value.length());
        int from = 0;
        int at = value.indexOf(PLACEHOLDER_PREFIX);
        while (at >= 0) {
            out.append(value, from, at);
            if (value.indexOf('}', at + PLACEHOLDER_PREFIX.length()) >= 0) {
                out.append('\\');
            }
            out.append(PLACEHOLDER_PREFIX);
            from = at + PLACEHOLDER_PREFIX.length();
            at = value.indexOf(PLACEHOLDER_PREFIX, from);
        }
        out.append(value, from, value.length());
        return out.toString();
    }

    /**
     * Parses {@code .env} content like python-dotenv {@code dotenv_values(interpolate=True)}.
     *
     * @param content file content
     * @param environment process environment used for interpolation after the file's own earlier values
     * @return values by key in file order (a key without {@code =} maps to {@code null})
     */
    public static Map<String, String> parse(String content, Map<String, String> environment) {
        Reader reader = new Reader(content.startsWith("\ufeff") ? content.substring(1) : content);
        Map<String, String> values = new LinkedHashMap<>();
        while (reader.hasNext()) {
            Binding binding = parseBinding(reader);
            if (binding.error) {
                LOG.warn("python-dotenv could not parse statement starting at line {}", binding.line);
            }
            if (binding.key != null) {
                String value = binding.value == null ? null : resolveVariables(binding.value, values, environment);
                values.put(binding.key, value);
            }
        }
        return values;
    }

    private static String resolveVariables(String value, Map<String, String> fileValues,
            Map<String, String> environment) {
        // override=True: the process environment first, then the values already read from the file on top.
        Map<String, String> env = new HashMap<>(environment);
        env.putAll(fileValues);
        Matcher matcher = POSIX_VARIABLE.matcher(value);
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (matcher.find()) {
            out.append(value, cursor, matcher.start());
            String variable = matcher.group("name");
            String fallback = matcher.group("default") == null ? "" : matcher.group("default");
            String resolved = env.containsKey(variable) ? env.get(variable) : fallback;
            out.append(resolved == null ? "" : resolved);
            cursor = matcher.end();
        }
        out.append(value, cursor, value.length());
        return out.toString();
    }

    private static Binding parseBinding(Reader reader) {
        int line = reader.line();
        try {
            reader.readRegex(MULTILINE_WHITESPACE);
            if (!reader.hasNext()) {
                return new Binding(null, null, false, line);
            }
            reader.readRegex(EXPORT);
            String key = parseKey(reader);
            reader.readRegex(WHITESPACE);
            String value;
            if ("=".equals(reader.peek(1))) {
                String equalSign = reader.readRegex(EQUAL_SIGN);
                // Whitespace after "=" followed by "#" means an empty value and an inline comment
                // ("KEY= # comment"); without whitespace ("KEY=#novalue") the "#" is part of the value.
                if (equalSign.length() > 1 && "#".equals(reader.peek(1))) {
                    value = "";
                } else {
                    value = parseValue(reader);
                }
            } else {
                value = null;
            }
            reader.readRegex(COMMENT);
            reader.readRegex(END_OF_LINE);
            return new Binding(key, value, false, line);
        } catch (ParseError exc) {
            reader.readRegex(REST_OF_LINE);
            return new Binding(null, null, true, line);
        }
    }

    private static String parseKey(Reader reader) {
        String c = reader.peek(1);
        if ("#".equals(c)) {
            return null;
        }
        if ("'".equals(c)) {
            return reader.readRegex(SINGLE_QUOTED_KEY);
        }
        return reader.readRegex(UNQUOTED_KEY);
    }

    private static String parseValue(Reader reader) {
        String c = reader.peek(1);
        if ("'".equals(c)) {
            return decodeEscapes(SINGLE_QUOTE_ESCAPES, reader.readRegex(SINGLE_QUOTED_VALUE));
        }
        if ("\"".equals(c)) {
            return decodeEscapes(DOUBLE_QUOTE_ESCAPES, reader.readRegex(DOUBLE_QUOTED_VALUE));
        }
        if (c.isEmpty() || "\n".equals(c) || "\r".equals(c)) {
            return "";
        }
        String part = reader.readRegex(UNQUOTED_VALUE);
        return INLINE_COMMENT.matcher(part).replaceAll("").stripTrailing();
    }

    private static String decodeEscapes(Pattern escapes, String value) {
        Matcher matcher = escapes.matcher(value);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(unescape(matcher.group().charAt(1))));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String unescape(char c) {
        switch (c) {
            case 'a':
                return "\u0007";
            case 'b':
                return "\b";
            case 'f':
                return "\f";
            case 'n':
                return "\n";
            case 'r':
                return "\r";
            case 't':
                return "\t";
            case 'v':
                return "\u000B";
            default:
                return String.valueOf(c);
        }
    }

    /** One parsed statement. */
    private static final class Binding {
        private final String key;
        private final String value;
        private final boolean error;
        private final int line;

        Binding(String key, String value, boolean error, int line) {
            this.key = key;
            this.value = value;
            this.error = error;
            this.line = line;
        }
    }

    /** python-dotenv {@code Error}: a statement does not match the grammar. */
    private static final class ParseError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ParseError(String message) {
            super(message);
        }
    }

    /** python-dotenv {@code Reader}: a cursor over the file content. */
    private static final class Reader {
        private final String string;
        private int position;

        Reader(String string) {
            this.string = string;
        }

        boolean hasNext() {
            return position < string.length();
        }

        int line() {
            int line = 1;
            for (int i = 0; i < position; i++) {
                char c = string.charAt(i);
                if (c == '\n' || c == '\r' && (i + 1 >= string.length() || string.charAt(i + 1) != '\n')) {
                    line++;
                }
            }
            return line;
        }

        String peek(int count) {
            return string.substring(position, Math.min(string.length(), position + count));
        }

        /** Matches at the cursor and returns group 1 (or the whole match when the pattern has no group). */
        String readRegex(Pattern pattern) {
            Matcher matcher = pattern.matcher(string);
            matcher.region(position, string.length());
            if (!matcher.lookingAt()) {
                throw new ParseError("read_regex: Pattern not found");
            }
            position = matcher.end();
            return matcher.groupCount() > 0 ? matcher.group(1) : matcher.group();
        }
    }
}
