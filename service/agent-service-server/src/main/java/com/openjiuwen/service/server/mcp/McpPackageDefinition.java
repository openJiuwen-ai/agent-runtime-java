/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Translates what a package declares: the server into the record of {@code state.json} and the {@link McpServerSpec} a
 * connection is opened with, the credentials file into the token dialog.
 *
 * @since 2026-12-28
 */
final class McpPackageDefinition {
    /** Variable that stands for the token of a login; the record holds the reference only. */
    static final String LOGIN_TOKEN = "OAUTH_ACCESS_TOKEN";

    private static final String AUTHORIZATION = "Authorization";
    private static final String COMMAND = "command";
    private static final String TRANSPORT = "transport";
    private static final String WORKING_DIRECTORY = "cwd";
    private static final Set<String> TRANSPORTS = Set.of("stdio", "sse", "http", "streamablehttp", "streamable-http",
            "streamable_http");

    /** Texts of the token dialog by their name in the credentials file. */
    private static final Map<String, String> DIALOG_TEXTS = Map.of("title", "title", "description", "description",
            "docUrl", "doc_url", "docLabel", "doc_label", "oauthDocUrl", "oauth_doc_url", "oauthSuccessPrefix",
            "oauth_success_prefix");
    private static final List<String> FIELD_TEXTS = List.of("label", "placeholder", "type", "description");

    private McpPackageDefinition() {
    }

    /**
     * Builds the entry of a package with a server. References of the form {@code ${VAR}} stay literal.
     *
     * @param item package of the type {@code stdio-mcp} or {@code remote-mcp}
     * @return the entry with the fields of the Python kernel
     */
    static Map<String, Object> entry(McpPackage item) {
        Map<String, Object> declared = item.integration();
        String type = McpServerDefinition.text(declared.get("type")).toLowerCase(Locale.ROOT);
        String command = McpServerDefinition.text(declared.get(COMMAND));
        String transport = McpServerDefinition.transportOf(
                Map.of(TRANSPORT, TRANSPORTS.contains(type) ? type : "", COMMAND, command));
        Map<String, Object> entry = emptyEntry(item);
        entry.put(TRANSPORT, transport);
        if (McpServerSpec.STDIO.equals(transport)) {
            // Relative arguments such as scripts/server.py refer to the package.
            entry.put(WORKING_DIRECTORY, item.root().toString());
        }
        if (!command.isEmpty()) {
            entry.put(COMMAND, command);
        }
        if (declared.get("args") instanceof List<?> args) {
            entry.put("args", McpServerDefinition.textList(args));
        }
        if (declared.get("env") instanceof Map<?, ?> env) {
            entry.put("env", McpServerDefinition.textMap(env));
        }
        if (!McpServerDefinition.text(declared.get("url")).isEmpty()) {
            entry.put("url", McpServerDefinition.text(declared.get("url")));
        }
        Map<String, String> headers = McpServerDefinition.textMap(declared.get("headers"));
        if (usesLogin(item) && McpPackage.TYPE_REMOTE.equals(item.integrationType())) {
            // The host does the login, so the package need not declare the header, and cannot declare another one.
            headers.keySet().removeIf(AUTHORIZATION::equalsIgnoreCase);
            headers.put(AUTHORIZATION, "Bearer ${" + LOGIN_TOKEN + "}");
        }
        if (!headers.isEmpty()) {
            entry.put("headers", headers);
        }
        if (declared.get("timeout") instanceof Number timeout && timeout.intValue() > 0) {
            entry.put("timeout_s", timeout.intValue());
        }
        entry.put("enabled", true);
        return entry;
    }

    /**
     * Builds the entry of a package without a server.
     *
     * @param item the package
     * @return the entry
     */
    static Map<String, Object> emptyEntry(McpPackage item) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", item.id());
        entry.put("server_id_scope", "mcp:" + item.id());
        return entry;
    }

    /**
     * Tells whether the package needs a login this server does for it.
     *
     * @param item the package
     * @return true for credentials of the type {@code oauth}
     */
    static boolean usesLogin(McpPackage item) {
        return McpPackage.CREDENTIALS_OAUTH.equals(item.credentialsType());
    }

    /**
     * Tells why this kernel does not connect a package, whatever its credentials are.
     *
     * @param item the package
     * @param catalog the servers of the user, which knows the rules for a server
     * @param isTenant whether the request belongs to a tenant of the enterprise edition
     * @return text for the user, empty when nothing speaks against it
     */
    static String refusal(McpPackage item, McpServerCatalog catalog, boolean isTenant) {
        if (McpPackage.TYPE_SKILLS.equals(item.integrationType())) {
            return "";
        }
        if (McpPackage.TYPE_CLI.equals(item.integrationType())) {
            return isTenant ? "command line connectors are not available in the enterprise edition" : "";
        }
        Map<String, Object> entry = entry(item);
        // Refused for a custom server only. A package runs in its own directory.
        entry.remove(WORKING_DIRECTORY);
        return catalog.refusal(entry).orElse("");
    }

    /**
     * Applies credentials to the server of a package.
     *
     * @param item package of the type {@code stdio-mcp} or {@code remote-mcp}
     * @param values looks up a variable, {@code null} or blank when it has no value
     * @return the server or the variables without a value
     */
    static McpServerDefinition.Resolution resolve(McpPackage item, Function<String, String> values) {
        Map<String, Object> entry = entry(item);
        entry.computeIfPresent(COMMAND, (key, command) -> ownProgram(item.root(), String.valueOf(command)));
        return McpServerDefinition.resolve(item.id(), entry, values);
    }

    /**
     * A program inside the package is given relative to it, but would be looked up relative to this process.
     *
     * @param root real path of the package directory
     * @param command declared command
     * @return absolute path of a program inside the package, else the command as it is
     */
    private static String ownProgram(Path root, String command) {
        try {
            Path relative = Path.of(command);
            Path program = root.resolve(relative).normalize();
            return !relative.isAbsolute() && relative.getNameCount() > 1 && program.startsWith(root)
                    && Files.isRegularFile(program) ? program.toString() : command;
        } catch (InvalidPathException e) {
            return command;
        }
    }

    /**
     * Returns the names of the values the credentials file requires.
     *
     * @param item the package
     * @return the names in the order of the file
     */
    static List<String> requiredTokens(McpPackage item) {
        List<String> names = new ArrayList<>();
        for (Map<?, ?> field : fields(item)) {
            String key = McpServerDefinition.text(field.get("key"));
            Object isRequired = field.get("required");
            if (isRequired != null && !Boolean.FALSE.equals(isRequired) && !key.isEmpty()) {
                names.add(key);
            }
        }
        return names;
    }

    /**
     * Returns the texts of the token dialog.
     *
     * @param item the package
     * @param missing names of the values the dialog asks for
     * @return fields of the answer, empty when the package declares none
     */
    static Map<String, Object> dialogTexts(McpPackage item, List<String> missing) {
        Map<String, Object> texts = new LinkedHashMap<>();
        if (!(item.credentials().get("fields") instanceof List<?>)) {
            return texts;
        }
        DIALOG_TEXTS.forEach((declared, name) -> {
            String text = plainText(item.credentials().get(declared));
            // The dialog opens the addresses, and the package is untrusted.
            if (!text.isEmpty() && (!name.endsWith("_url") || text.matches("(?i)https?://.*"))) {
                texts.put(name, text);
            }
        });
        Map<String, Object> hints = new LinkedHashMap<>();
        for (Map<?, ?> field : fields(item)) {
            String key = McpServerDefinition.text(field.get("key"));
            if (missing.contains(key)) {
                Map<String, Object> hint = new LinkedHashMap<>();
                FIELD_TEXTS.stream().filter(text -> !plainText(field.get(text)).isEmpty())
                        .forEach(text -> hint.put(text, field.get(text)));
                hints.put(key, hint);
            }
        }
        if (!hints.isEmpty()) {
            texts.put("fields", hints);
        }
        return texts;
    }

    /**
     * Replaces the values that look like a secret, by the rule for custom servers.
     *
     * @param name package id
     * @param fields an entry or a record
     * @return a copy fit for an answer
     */
    static Map<String, Object> masked(String name, Map<String, Object> fields) {
        Map<String, Object> result = new LinkedHashMap<>(fields);
        McpCards.maskedItem(name, fields).forEach((key, value) -> result.computeIfPresent(key, (same, old) -> value));
        return result;
    }

    private static List<Map<?, ?>> fields(McpPackage item) {
        List<Map<?, ?>> result = new ArrayList<>();
        if (item.credentials().get("fields") instanceof List<?> fields) {
            fields.forEach(field -> {
                if (field instanceof Map<?, ?> declared) {
                    result.add(declared);
                }
            });
        }
        return result;
    }

    private static String plainText(Object value) {
        return value instanceof String text ? text : "";
    }
}
