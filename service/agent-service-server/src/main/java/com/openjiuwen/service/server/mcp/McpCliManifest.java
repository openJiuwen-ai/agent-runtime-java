/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Description of the program of a package of the type {@code cli}, reduced to the commands of this platform.
 *
 * @param runtime what the program needs, for example {@code node}; may be empty
 * @param installCommand command that installs the pinned version, may be empty
 * @param versionCommand command that prints the version, may be empty
 * @param version the pinned version, may be empty
 * @param steps login steps in their order
 * @param logoutCommand may be empty
 * @param statusCommand command that prints the login state, may be empty
 * @param statusPattern regular expression the state must match, empty when there is none
 * @param statusFields fields and values the state must have, used when there is no pattern
 * @param isBrowserOpenedByProgram whether the program opens the login address itself
 * @since 2026-12-28
 */
record McpCliManifest(String runtime, String installCommand, String versionCommand, String version, List<Step> steps,
        String logoutCommand, String statusCommand, String statusPattern, Map<String, Object> statusFields,
        boolean isBrowserOpenedByProgram) {
    private static final String DOMAIN = "authUrlDomain";
    private static final String WAIT = "authWaitForExit";

    /**
     * Reads the integration file of a package. A part of the wrong form counts as missing, as in Python.
     *
     * @param file content of the file
     * @param platform key of the platform, see {@link #platform}
     * @return the description
     */
    static McpCliManifest of(Map<String, Object> file, String platform) {
        Map<String, Object> versionCheck = object(file.get("versionCheck"));
        String version = text(versionCheck.get("minVersion"));
        // The output of the other commands belongs to one version, so the package names it in the install command.
        String install = command(file.get("init"), platform);
        if (!version.isEmpty()) {
            install = install.replace("{version}", version);
        }
        Object status = file.get("status");
        Object pattern = file.get("statusMatch");
        if (!(pattern instanceof String given) || given.isEmpty()) {
            pattern = object(status).get("statusMatch");
        }
        return new McpCliManifest(text(object(file.get("runtime")).get("type")), install,
                command(versionCheck.get("command"), platform), version, steps(file, platform),
                command(file.get("unAuth"), platform), command(status, platform),
                pattern instanceof String found ? found : "", object(file.get("statusMatchJson")),
                Boolean.TRUE.equals(file.get("authSuppressBrowser")));
    }

    /**
     * Returns the key of a platform in the maps of commands.
     *
     * @param systemName value of the system property {@code os.name}
     * @return {@code win32}, {@code darwin}, {@code linux} or the name in lower case
     */
    static String platform(String systemName) {
        String name = systemName.toLowerCase(Locale.ROOT);
        if (name.startsWith("windows")) {
            return "win32";
        }
        return name.startsWith("mac") ? "darwin" : name;
    }

    private static List<Step> steps(Map<String, Object> file, String platform) {
        List<Step> result = new ArrayList<>();
        Object declared = file.get("auth");
        if (declared instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?>) {
                    result.add(step(object(item), platform));
                }
            }
        }
        Map<String, Object> only = object(declared);
        if (!only.isEmpty()) {
            // A single step takes the settings of the file for those it does not have.
            only.putIfAbsent(DOMAIN, file.get(DOMAIN));
            only.putIfAbsent(WAIT, file.get(WAIT));
            result.add(step(only, platform));
        }
        return result;
    }

    private static Step step(Map<String, Object> step, String platform) {
        return new Step(command(step.containsKey("command") ? step.get("command") : step, platform),
                command(step.get("skipIf"), platform), text(step.get(DOMAIN)), Boolean.TRUE.equals(step.get(WAIT)));
    }

    /**
     * Picks a command: a text is for every platform, a map without this platform offers that of another one.
     *
     * @param value a command text or a map from platform to command, null when the package has none
     * @param platform key of the platform, see {@link #platform}
     * @return the command, empty when there is none
     */
    private static String command(Object value, String platform) {
        if (value instanceof String all) {
            return all;
        }
        Map<String, Object> commands = object(value);
        for (String key : List.of(platform, "linux", "darwin", "win32")) {
            if (commands.get(key) instanceof String command && !command.isEmpty()) {
                return command;
            }
        }
        return "";
    }

    private static Map<String, Object> object(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        return result;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * One login step.
     *
     * @param command the command, empty when there is none for this platform
     * @param skipCommand command that succeeds when the step is not needed, may be empty
     * @param domain host the login address contains, empty when the command prints none
     * @param isWaiting whether the command runs until the user has logged in
     */
    record Step(String command, String skipCommand, String domain, boolean isWaiting) {
    }
}
