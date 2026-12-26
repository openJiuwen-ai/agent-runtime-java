/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Composes the effective permission policy from a global, a user and a session layer.
 *
 * <p>This is the reference implementation's {@code compose_host_effective_permissions}, rule for rule.
 * Effective means Global, then User, then Session:</p>
 *
 * <ul>
 *   <li>A tool the global or the user layer denies stays denied; nothing below lifts a deny.</li>
 *   <li>A user {@code allow} relaxes a global {@code ask}; a session {@code allow} relaxes a user or a
 *       global {@code ask}. The session layer cannot tighten: its {@code ask} and {@code deny} entries and
 *       its {@code enabled} key are dropped before the policy is composed.</li>
 *   <li>Rules and approval overrides are concatenated in layer order.</li>
 *   <li>The file guard takes the paths of all three layers; the net guard and the shell guard are composed
 *       from the global and the user layer only, and a user entry never widens a global deny.</li>
 * </ul>
 *
 * <p>The class works on plain maps and writes no file, so the composition can be verified without a
 * storage.
 *
 * @since 2026-12-24
 */
public final class PermissionCompose {
    /** The three levels a tool can be at. */
    public static final Set<String> TOOL_LEVELS = Set.of("allow", "ask", "deny");

    /**
     * Session layer keys that are dropped before the policy is composed: the session cannot tighten or
     * switch the engine off.
     */
    private static final Set<String> SESSION_DROP = Set.of("deny_tools", "ask_tools", "enabled");
    private static final List<String> FALSE_STRINGS = List.of("false", "0", "no", "off");

    private PermissionCompose() {
    }

    /**
     * Composes the effective policy of three layers.
     *
     * @param globalPermissions the global layer, from {@code config.yaml}; may be {@code null}
     * @param userPermissions the user layer; may be {@code null}
     * @param sessionPermissions the session layer; may be {@code null}
     * @return the effective policy, never {@code null}
     */
    public static Map<String, Object> compose(Map<String, Object> globalPermissions,
            Map<String, Object> userPermissions, Map<String, Object> sessionPermissions) {
        Map<String, Object> global = mapOrEmpty(globalPermissions);
        Map<String, Object> user = mapOrEmpty(userPermissions);
        Map<String, Object> session = new LinkedHashMap<>();
        mapOrEmpty(sessionPermissions).forEach((key, value) -> {
            if (!SESSION_DROP.contains(key)) {
                session.put(key, value);
            }
        });

        Map<String, String> globalLevels = namedLevels(global, false);
        Map<String, String> userLevels = namedLevels(user, false);
        Map<String, String> sessionLevels = namedLevels(session, true);

        Map<String, String> tools = new TreeMap<>();
        List<String> denyTools = new ArrayList<>();
        List<String> askTools = new ArrayList<>();
        List<String> allowTools = new ArrayList<>();
        for (String name : union(globalLevels, userLevels, sessionLevels)) {
            String level = pickLevel(globalLevels.get(name), userLevels.get(name), sessionLevels.get(name));
            if (level == null) {
                continue;
            }
            tools.put(name, level);
            switch (level) {
                case "deny" -> denyTools.add(name);
                case "ask" -> askTools.add(name);
                default -> allowTools.add(name);
            }
        }

        Map<String, Object> out = deepCopy(global);
        out.put("tools", tools);
        out.put("deny_tools", denyTools);
        out.put("ask_tools", askTools);
        out.put("allow_tools", allowTools);
        // A policy without the key is off, the way the reference implementation reads it.
        out.put("enabled", truth(out.get("enabled")));
        out.put("rules", mergeLists(global.get("rules"), user.get("rules"), session.get("rules")));
        out.put("approval_overrides", mergeLists(global.get("approval_overrides"), user.get("approval_overrides"),
                session.get("approval_overrides")));

        Map<String, Object> fileGuard = global.get("file_guard") instanceof Map<?, ?> guard ? deepCopy(section(guard))
                : new LinkedHashMap<>();
        for (Map<String, Object> layer : List.of(user, session)) {
            if (!(layer.get("file_guard") instanceof Map<?, ?> overlay)
                    || !(overlay.get("paths") instanceof List<?> extra)) {
                continue;
            }
            List<Object> paths = fileGuard.get("paths") instanceof List<?> existing ? new ArrayList<>(existing)
                    : new ArrayList<>();
            for (Object item : extra) {
                if (item instanceof Map<?, ?>) {
                    paths.add(deepCopy(section(item)));
                }
            }
            fileGuard.put("paths", paths);
        }
        if (!fileGuard.isEmpty()) {
            out.put("file_guard", fileGuard);
        }
        out.put("net_guard", composeNetGuard(global, user));
        out.put("shell_guard", composeShellGuard(global, user));
        return out;
    }

    /**
     * The level one tool is at in a layer, read from its {@code tools} map or from its level lists.
     *
     * @param layer the layer
     * @param name the tool name
     * @return the level, or {@code null} when the layer does not name the tool
     */
    public static String levelOf(Map<String, Object> layer, String name) {
        return layer == null ? null : namedLevels(layer, false).get(name);
    }

    /**
     * The names of the tools a layer puts at one level, in the order the layer lists them.
     *
     * @param layer the layer
     * @param level {@code allow}, {@code ask} or {@code deny}
     * @return the names, without duplicates
     */
    public static List<String> namesAtLevel(Map<String, Object> layer, String level) {
        List<String> names = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        if (layer != null && layer.get("tools") instanceof Map<?, ?> tools) {
            tools.forEach((key, value) -> {
                String name = String.valueOf(key).strip();
                if (!name.isEmpty() && level.equals(scalarLevel(value)) && seen.add(name)) {
                    names.add(name);
                }
            });
        }
        for (String name : stringList(layer == null ? null : layer.get(level + "_tools"))) {
            if (seen.add(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Resolves the effective level of one tool from the three layers.
     *
     * @param globalLevel the level in the global layer, may be {@code null}
     * @param userLevel the level in the user layer, may be {@code null}
     * @param sessionLevel the level in the session layer, may be {@code null}
     * @return the level, or {@code null} when no layer names the tool
     */
    public static String pickLevel(String globalLevel, String userLevel, String sessionLevel) {
        if ("deny".equals(globalLevel) || "deny".equals(userLevel)) {
            return "deny";
        }
        if ("allow".equals(sessionLevel)) {
            return "allow";
        }
        if ("allow".equals(userLevel)) {
            return "allow";
        }
        if ("ask".equals(globalLevel) || "ask".equals(userLevel)) {
            return "ask";
        }
        if ("allow".equals(globalLevel)) {
            return "allow";
        }
        return globalLevel != null ? globalLevel : userLevel != null ? userLevel : sessionLevel;
    }

    /**
     * Reads a scalar level, which may be written as {@code {"*": level}}.
     *
     * @param raw the raw value
     * @return the level, or {@code null} when the value names none
     */
    public static String scalarLevel(Object raw) {
        Object value = raw instanceof Map<?, ?> map ? map.get("*") : raw;
        if (!(value instanceof String text)) {
            return null;
        }
        String level = text.strip().toLowerCase(java.util.Locale.ROOT);
        return TOOL_LEVELS.contains(level) ? level : null;
    }

    /**
     * Tells whether a value reads as true. The reference implementation applies Python truthiness, where
     * {@code 1} is true; the YAML file may carry the switch as a number.
     *
     * @param value the raw value
     * @return whether the switch is on
     */
    public static boolean truth(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean isFlagged) {
            return isFlagged;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0d;
        }
        if (value instanceof String text) {
            return !text.isBlank() && !FALSE_STRINGS.contains(text.strip().toLowerCase(java.util.Locale.ROOT));
        }
        if (value instanceof java.util.Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    /**
     * The levels of every tool a layer names; with {@code shouldDropTighten}, only its {@code allow} entries are kept.
     *
     * @param layer the layer to read the levels of
     * @param shouldDropTighten {@code true} to keep only the {@code allow} entries
     * @return the level of every tool the layer names
     */
    private static Map<String, String> namedLevels(Map<String, Object> layer, boolean shouldDropTighten) {
        Map<String, String> out = new LinkedHashMap<>();
        if (layer.get("tools") instanceof Map<?, ?> tools) {
            tools.forEach((key, value) -> {
                String name = String.valueOf(key).strip();
                String level = scalarLevel(value);
                if (name.isEmpty() || level == null || (shouldDropTighten && !"allow".equals(level))) {
                    return;
                }
                out.put(name, level);
            });
        }
        List<Map.Entry<String, String>> lists = shouldDropTighten ? List.of(Map.entry("allow_tools", "allow"))
                : List.of(Map.entry("deny_tools", "deny"), Map.entry("ask_tools", "ask"),
                        Map.entry("allow_tools", "allow"));
        for (Map.Entry<String, String> entry : lists) {
            for (String name : stringList(layer.get(entry.getKey()))) {
                out.put(name, entry.getValue());
            }
        }
        return out;
    }

    private static Map<String, Object> composeNetGuard(Map<String, Object> global, Map<String, Object> user) {
        Map<String, Object> globalGuard = section(global.get("net_guard"));
        Map<String, Object> userGuard = section(user.get("net_guard"));
        String globalDefault = netAction(globalGuard.get("defaults"));
        String userDefault = netAction(userGuard.get("defaults"));
        String defaults;
        if ("deny".equals(globalDefault) && "allow".equals(userDefault)) {
            defaults = "deny";
        } else if (userDefault != null) {
            defaults = userDefault;
        } else if (globalDefault != null) {
            defaults = globalDefault;
        } else {
            defaults = "allow";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        boolean isEnabled = globalGuard.containsKey("enabled") ? truth(globalGuard.get("enabled")) : true;
        out.put("enabled", isEnabled);
        out.put("defaults", defaults);
        out.put("urls", mergeNetUrls(globalGuard.get("urls"), userGuard.get("urls")));
        return out;
    }

    private static String netAction(Object raw) {
        Object value = raw;
        if (raw instanceof Map<?, ?> map) {
            value = map.get("action") != null ? map.get("action") : map.get("fetch");
        }
        if (!(value instanceof String text)) {
            return null;
        }
        String action = text.strip().toLowerCase(java.util.Locale.ROOT);
        return "allow".equals(action) || "deny".equals(action) ? action : null;
    }

    /**
     * Merges URL rules; a deny is never lifted by a later allow.
     *
     * @param globalUrls the URL rules of the global layer
     * @param userUrls the URL rules of the user layer
     * @return the merged URL rules
     */
    private static Map<String, String> mergeNetUrls(Object globalUrls, Object userUrls) {
        Map<String, String> merged = new LinkedHashMap<>();
        for (Object layer : new Object[] {globalUrls, userUrls}) {
            if (!(layer instanceof Map<?, ?> urls)) {
                continue;
            }
            for (Map.Entry<?, ?> entry : urls.entrySet()) {
                String pattern = String.valueOf(entry.getKey()).strip();
                String action = netAction(entry.getValue());
                if (pattern.isEmpty() || action == null) {
                    continue;
                }
                String existing = merged.get(pattern);
                if ("deny".equals(existing) && "allow".equals(action)) {
                    continue;
                }
                merged.put(pattern, "deny".equals(existing) || "deny".equals(action) ? "deny" : "allow");
            }
        }
        return merged;
    }

    /**
     * Global and user only; the user flag wins, and a flag that is missing or not a boolean is on.
     *
     * @param global the global layer
     * @param user the user layer
     * @return the composed shell guard
     */
    private static Map<String, Object> composeShellGuard(Map<String, Object> global, Map<String, Object> user) {
        Map<String, Object> globalGuard = section(global.get("shell_guard"));
        Map<String, Object> userGuard = section(user.get("shell_guard"));
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("unknown_structure", "interpreter_sink")) {
            Object flag = userGuard.get(key) instanceof Boolean ? userGuard.get(key)
                    : globalGuard.get(key) instanceof Boolean ? globalGuard.get(key) : Boolean.TRUE;
            out.put(key, flag);
        }
        return out;
    }

    private static Set<String> union(Map<String, String>... levels) {
        Set<String> names = new TreeSet<>();
        for (Map<String, String> level : levels) {
            names.addAll(level.keySet());
        }
        return names;
    }

    private static List<Object> mergeLists(Object... layers) {
        List<Object> out = new ArrayList<>();
        for (Object layer : layers) {
            if (!(layer instanceof List<?> list)) {
                continue;
            }
            for (Object item : list) {
                if (item instanceof Map<?, ?>) {
                    out.add(deepCopy(section(item)));
                }
            }
        }
        return out;
    }

    /**
     * A value that is a list of strings, each stripped, in order; anything else is an empty list.
     *
     * @param raw the raw value as the caller submitted it
     * @return the strings, or an empty list
     */
    public static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text && !text.strip().isEmpty()) {
                    out.add(text.strip());
                }
            }
        }
        return out;
    }

    /**
     * The value as a string-keyed copy, or an empty map when it is not a map.
     *
     * @param raw the raw value as the caller submitted it
     * @return the value as a string-keyed copy, or an empty map
     */
    private static Map<String, Object> section(Object raw) {
        return raw instanceof Map<?, ?> map ? section(map) : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((key, value) -> out.put(String.valueOf(key), value));
        }
        return out;
    }

    /**
     * A copy in which every nested map is copied as well, so the caller may change it freely.
     *
     * @param raw the document to copy; it may be null
     * @return a copy in which every nested map and list is copied, with the other values kept as they are; an empty
     *         map if the document is null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> deepCopy(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((key, value) -> out.put(String.valueOf(key), deepCopyValue(value)));
        }
        return out;
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return deepCopy(map);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(deepCopyValue(item));
            }
            return out;
        }
        return value;
    }

    private static Map<String, Object> mapOrEmpty(Map<String, Object> raw) {
        return raw == null ? new LinkedHashMap<>() : raw;
    }
}
