/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Prepares the start of a program of a connector package: its arguments, its file and its environment.
 *
 * @since 2026-12-28
 */
final class McpCliCommand {
    private static final Set<String> SHELLS = Set.of("bash", "cmd", "/bin/sh", "sh");
    private static final Pattern VARIABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** Names of settings that hold a secret, for example {@code NPM_CONFIG__AUTH}. */
    private static final Pattern SECRET_NAME = Pattern.compile("AUTH|TOKEN|PASSWORD|SECRET|OTP");

    /** Variables of the server a program gets. Everything else stays here: it includes API keys and link secrets. */
    private static final Set<String> INHERITED = Set.of("PATH", "HOME", "USER", "LOGNAME", "SHELL", "TZ", "LANG",
            "LANGUAGE", "TMPDIR", "TMP", "TEMP",
            // Network access.
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR",
            "NODE_EXTRA_CA_CERTS", "REQUESTS_CA_BUNDLE",
            // Where programs keep their files, and what they need to open a browser or the key ring.
            "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME", "XDG_RUNTIME_DIR", "DISPLAY",
            "WAYLAND_DISPLAY", "XAUTHORITY", "DBUS_SESSION_BUS_ADDRESS", "BROWSER",
            // Windows programs do not start without these.
            "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "COMSPEC", "PATHEXT", "APPDATA", "LOCALAPPDATA", "PROGRAMDATA",
            "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432", "USERPROFILE", "USERNAME", "HOMEDRIVE", "HOMEPATH",
            "PSMODULEPATH", "PROCESSOR_ARCHITECTURE");
    private static final List<String> INHERITED_PREFIXES = List.of("LC_", "NPM_CONFIG_", "PIP_");

    private McpCliCommand() {
    }

    /**
     * Splits a command into arguments by the rules of {@code shlex.split} in Python. No shell takes part: variables,
     * pipes and patterns stay as they are written.
     *
     * @param command the command
     * @return the arguments, at least one
     * @throws IllegalArgumentException when the command is empty, not complete or calls a shell
     */
    static List<String> split(String command) {
        List<String> parts = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        boolean isOpen = false;
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote == '\'' && c != '\'') {
                part.append(c);
            } else if (quote != 0 && c == quote) {
                quote = 0;
            } else if (c == '\\') {
                i++;
                if (i == command.length()) {
                    throw new IllegalArgumentException("No escaped character");
                }
                char next = command.charAt(i);
                if (quote != 0 && next != '\\' && next != quote) {
                    part.append(c);
                }
                part.append(next);
                isOpen = true;
            } else if (quote != 0) {
                part.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
                isOpen = true;
            } else if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                if (isOpen) {
                    parts.add(part.toString());
                    part.setLength(0);
                    isOpen = false;
                }
            } else {
                part.append(c);
                isOpen = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("No closing quotation");
        }
        if (isOpen) {
            parts.add(part.toString());
        }
        return checked(parts);
    }

    private static List<String> checked(List<String> parts) {
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("empty command");
        }
        String first = parts.get(0).toLowerCase(Locale.ROOT);
        if (SHELLS.contains(first)) {
            throw new IllegalArgumentException("refusing to run shell binary '" + first + "' as first arg");
        }
        if (parts.size() > 1 && "-c".equals(parts.get(1))) {
            throw new IllegalArgumentException("refusing '-c' as second arg (shell invocation)");
        }
        return parts;
    }

    /**
     * Replaces the bare name of a program by its file. Java would search the path of the server instead of the one
     * the program gets, and Windows would not find {@code npm.cmd} under the name {@code npm}.
     *
     * @param arguments the arguments
     * @param environment environment of the program
     * @param isWindows whether to use the rules of Windows
     * @return the arguments with the file in the first place
     * @throws NoSuchFileException when the path has no such program
     */
    static List<String> resolve(List<String> arguments, Map<String, String> environment, boolean isWindows)
            throws NoSuchFileException {
        String name = arguments.get(0);
        if (name.indexOf('/') >= 0 || (isWindows && name.indexOf('\\') >= 0)) {
            return arguments;
        }
        List<String> suffixes = isWindows ? suffixes(name, environment.getOrDefault("PATHEXT", ".COM;.EXE;.BAT;.CMD"))
                : List.of("");
        for (String directory : environment.getOrDefault("PATH", "").split(isWindows ? ";" : ":")) {
            for (String suffix : suffixes) {
                try {
                    Path file = Path.of(directory).resolve(name + suffix);
                    if (file.isAbsolute() && Files.isRegularFile(file) && Files.isExecutable(file)) {
                        List<String> result = new ArrayList<>(arguments);
                        result.set(0, file.toString());
                        return result;
                    }
                } catch (InvalidPathException e) {
                    // Not a directory of this system, or not the name of a file: nothing can be found there.
                    continue;
                }
            }
        }
        throw new NoSuchFileException(name);
    }

    private static List<String> suffixes(String name, String declared) {
        List<String> all = List.of(declared.split(";"));
        String lower = name.toLowerCase(Locale.ROOT);
        boolean isComplete = all.stream()
                .anyMatch(suffix -> !suffix.isEmpty() && lower.endsWith(suffix.toLowerCase(Locale.ROOT)));
        return isComplete ? List.of("") : all;
    }

    /**
     * Builds the environment of a program. Python passes the whole environment of the server; here the package gets
     * only what a program needs to run, and its own credentials.
     *
     * @param server environment of the server
     * @param mcpDirectory MCP directory of the user
     * @param credentials credentials of the package
     * @param isWindows whether to use the rules of Windows
     * @return the environment; names are not case-sensitive on Windows
     */
    static Map<String, String> environment(Map<String, String> server, Path mcpDirectory,
            Map<String, String> credentials, boolean isWindows) {
        Map<String, String> result = isWindows ? new TreeMap<>(String.CASE_INSENSITIVE_ORDER) : new TreeMap<>();
        server.forEach((name, value) -> {
            if (isInherited(name.toUpperCase(Locale.ROOT))) {
                result.put(name, value);
            }
        });
        String home = result.get("HOME");
        if (!isWindows && home != null && !home.isBlank()) {
            // pip installs programs here when it may not write to the system.
            result.merge("PATH", home + "/.local/bin", (path, added) -> path + ":" + added);
        }
        // Packages with own scripts find them through this variable.
        dataDirectory(mcpDirectory.toAbsolutePath().normalize())
                .ifPresent(data -> result.put("JIUWENSWARM_DATA_DIR", data.toString()));
        credentials.forEach((name, value) -> {
            if (value != null && value.indexOf('\0') < 0 && VARIABLE_NAME.matcher(name).matches()) {
                result.put(name, value);
            }
        });
        return result;
    }

    private static boolean isInherited(String name) {
        return INHERITED.contains(name)
                || (INHERITED_PREFIXES.stream().anyMatch(name::startsWith) && !SECRET_NAME.matcher(name).find());
    }

    /**
     * Finds the directory whose {@code agent/workspace/mcp} is the MCP directory.
     *
     * @param mcpDirectory absolute, normalised MCP directory of the user
     * @return the data directory, empty for another layout
     */
    private static Optional<Path> dataDirectory(Path mcpDirectory) {
        Path parent = mcpDirectory;
        for (String name : List.of("mcp", "workspace", "agent")) {
            if (parent == null || !parent.endsWith(name)) {
                return Optional.empty();
            }
            parent = parent.getParent();
        }
        return Optional.ofNullable(parent);
    }
}
