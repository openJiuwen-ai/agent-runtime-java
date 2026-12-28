/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Translates the definition of one MCP server between its three forms: the parameters of {@code mcp.register_custom},
 * the record in {@code state.json} and the {@link McpServerSpec} a connection is opened with.
 *
 * <p>Records are read leniently, because another program can have written them. References of the form {@code ${VAR}}
 * stay literal in the record and are replaced only in the spec.
 *
 * @since 2026-12-23
 */
final class McpServerDefinition {
    /** Keys an edit always replaces: the form shows them all and leaves out the empty ones. */
    private static final List<String> REQUIRED_KEYS = List.of("transport", "command", "args", "env", "url", "headers",
            "server_id_scope", "integration_type");

    /** Keys the personal form does not know. An edit changes one of them only when the request contains it. */
    private static final List<String> OPTIONAL_KEYS = List.of("timeout_s", "cwd", "dynamic_token_url", "ssl_verify",
            "server_tls_verify");

    /** Same rule as the Python kernel, where {@code \w} covers letters of every script. */
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{(\\w+)}", Pattern.UNICODE_CHARACTER_CLASS);

    private McpServerDefinition() {
    }

    /**
     * Result of replacing the references of a definition.
     *
     * @param spec the server, {@code null} when values are missing or the definition is not usable
     * @param missing names of the variables without a value, sorted
     * @since 2026-12-23
     */
    record Resolution(McpServerSpec spec, List<String> missing) {
    }

    /**
     * Validates the parameters of {@code mcp.register_custom}.
     *
     * @param name server name
     * @param params parameters of the request
     * @return the definition part of a record; {@code null} stands for an optional key to remove
     * @throws McpRequestException when a required parameter is missing or the transport is unknown
     */
    static Map<String, Object> fromParams(String name, Map<String, Object> params) {
        String transport = switch (text(params.get("transport")).toLowerCase(Locale.ROOT)) {
            case "stdio" -> McpServerSpec.STDIO;
            case "sse" -> McpServerSpec.SSE;
            case "http", "streamable-http", "streamable_http" -> McpServerSpec.STREAMABLE_HTTP;
            default -> throw McpRequestException.badRequest(
                    "transport must be one of stdio|sse|http|streamable-http");
        };
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("transport", transport);
        definition.put("server_id_scope", "mcp:" + name);
        if (McpServerSpec.STDIO.equals(transport)) {
            putCommand(definition, text(params.get("command")), params.get("args"));
            definition.put("integration_type", "stdio-mcp");
        } else {
            String url = text(params.get("url"));
            if (url.isEmpty()) {
                throw McpRequestException.badRequest("remote transport requires url");
            }
            definition.put("url", url);
            if (params.get("headers") instanceof Map<?, ?> headers) {
                definition.put("headers", textMap(headers));
            }
            definition.put("integration_type", "remote-mcp");
        }
        if (params.get("env") instanceof Map<?, ?> env) {
            definition.put("env", textMap(env));
        }
        // This kernel applies only the timeout. It stores the settings of the enterprise form so that the form shows
        // them again and the Python kernel finds them. A working directory can be cleared, but not set, as in Python.
        putIfSent(definition, params, "timeout_s",
                value -> value instanceof Number timeout && timeout.intValue() > 0 ? timeout.intValue() : null);
        putIfSent(definition, params, "dynamic_token_url", value -> text(value).isEmpty() ? null : text(value));
        putIfSent(definition, params, "ssl_verify", value -> value instanceof Boolean ? value : null);
        putIfSent(definition, params, "server_tls_verify", value -> value instanceof Boolean ? value : null);
        if (params.containsKey("cwd") && text(params.get("cwd")).isEmpty()) {
            definition.put("cwd", null);
        }
        return definition;
    }

    /**
     * Applies an edit to a record. A header the user removed must not be sent any more, so nothing of what the form
     * shows survives. The optional keys belong to one transport and end with it.
     *
     * @param server record to change
     * @param definition result of {@link #fromParams}
     */
    static void replace(Map<String, Object> server, Map<String, Object> definition) {
        if (!transportOf(server).equals(definition.get("transport"))) {
            OPTIONAL_KEYS.forEach(server::remove);
        }
        REQUIRED_KEYS.forEach(server::remove);
        server.putAll(definition);
        OPTIONAL_KEYS.forEach(key -> server.remove(key, null));
    }

    /**
     * Returns the transport of a record under the name {@link McpServerSpec} uses.
     *
     * @param server the record
     * @return the transport
     */
    static String transportOf(Map<String, Object> server) {
        return switch (text(server.get("transport")).toLowerCase(Locale.ROOT)) {
            case "stdio" -> McpServerSpec.STDIO;
            case "sse" -> McpServerSpec.SSE;
            case "" -> text(server.get("command")).isEmpty() ? McpServerSpec.STREAMABLE_HTTP : McpServerSpec.STDIO;
            default -> McpServerSpec.STREAMABLE_HTTP;
        };
    }

    /**
     * Tells whether an address contains a {@code ${VAR}} reference in front of its query.
     *
     * @param url address as registered, references not replaced
     * @return whether a resolved credential could end up in the host or path
     */
    static boolean hasReferenceBeforeQuery(String url) {
        return REFERENCE.matcher(url.split("[?#]", 2)[0]).find();
    }

    /**
     * Replaces the references in the fields the transport uses. References in unused fields do not count as missing, so
     * a leftover of an earlier definition never asks the user for a token nobody needs.
     *
     * @param name server name
     * @param server the record
     * @param values looks up a variable, {@code null} or blank when it has no value
     * @return the spec or the missing names; neither when the record has no command or address
     */
    static Resolution resolve(String name, Map<String, Object> server, Function<String, String> values) {
        String transport = transportOf(server);
        boolean isStdio = McpServerSpec.STDIO.equals(transport);
        Set<String> missing = new TreeSet<>();
        Function<String, String> replace = value -> replaceReferences(value, values, missing);

        String command = isStdio ? text(server.get("command")) : "";
        List<String> args = isStdio ? textList(server.get("args")).stream().map(replace).toList() : List.of();
        Map<String, String> env = isStdio ? replaceValues(server.get("env"), replace) : Map.of();
        String url = isStdio ? "" : replace.apply(text(server.get("url")));
        Map<String, String> headers = isStdio ? Map.of() : replaceValues(server.get("headers"), replace);
        if (!missing.isEmpty() || (isStdio ? command : url).isEmpty()) {
            return new Resolution(null, List.copyOf(missing));
        }
        Duration timeout = server.get("timeout_s") instanceof Number seconds && seconds.longValue() > 0
                ? Duration.ofSeconds(seconds.longValue()) : null;
        String directory = isStdio ? text(server.get("cwd")) : "";
        return new Resolution(new McpServerSpec(name, transport, command, args, env, url, headers, timeout,
                directory), List.of());
    }

    /**
     * Returns a value as text without surrounding white space.
     *
     * @param value any value
     * @return the text, empty for {@code null}
     */
    static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * Returns a list as texts.
     *
     * @param value any value
     * @return the elements, empty when the value is not a list
     */
    static List<String> textList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof Collection<?> items) {
            items.forEach(item -> result.add(item == null ? "" : String.valueOf(item)));
        }
        return result;
    }

    /**
     * Returns an object as text to text.
     *
     * @param value any value
     * @return the entries, empty when the value is not an object
     */
    static Map<String, String> textMap(Object value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> entries) {
            entries.forEach((key, item) -> result.put(String.valueOf(key), item == null ? "" : String.valueOf(item)));
        }
        return result;
    }

    /**
     * Without explicit arguments the command field may hold the whole call, for example {@code npx -y server}.
     *
     * @param definition the definition that receives the command and its arguments
     * @param command the command that starts the server, which may hold the whole call
     * @param args the explicit arguments of the command, may be absent
     */
    private static void putCommand(Map<String, Object> definition, String command, Object args) {
        if (command.isEmpty()) {
            throw McpRequestException.badRequest("stdio transport requires command");
        }
        if (args instanceof Collection<?>) {
            definition.put("command", command);
            definition.put("args", textList(args));
        } else if (text(args).isEmpty()) {
            List<String> parts = Arrays.asList(command.split("\\s+"));
            definition.put("command", parts.get(0));
            definition.put("args", new ArrayList<>(parts.subList(1, parts.size())));
        } else {
            definition.put("command", command);
            definition.put("args", new ArrayList<>(List.of(String.valueOf(args))));
        }
    }

    private static void putIfSent(Map<String, Object> definition, Map<String, Object> params, String key,
            Function<Object, Object> valid) {
        if (params.containsKey(key)) {
            definition.put(key, valid.apply(params.get(key)));
        }
    }

    private static Map<String, String> replaceValues(Object value, Function<String, String> replace) {
        Map<String, String> result = textMap(value);
        result.replaceAll((key, item) -> replace.apply(item));
        return result;
    }

    private static String replaceReferences(String value, Function<String, String> values, Set<String> missing) {
        return REFERENCE.matcher(value).replaceAll(match -> {
            String replacement = values.apply(match.group(1));
            if (replacement == null || replacement.isBlank()) {
                missing.add(match.group(1));
                return Matcher.quoteReplacement(match.group());
            }
            return Matcher.quoteReplacement(replacement);
        });
    }
}
