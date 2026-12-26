/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.server.session.SessionPaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Reads, composes and persists the three permission layers of one session root.
 *
 * <p>The layers are three documents. The global layer is the built-in policy of the harness with the
 * {@code permissions} section of the {@code config.yaml} the instance reads over it; the user layer is
 * {@code user_permissions.yaml} beside that file; the session layer is {@code session_permissions.yaml} inside
 * the directory of the session. The two files have the names and the shapes of the reference implementation,
 * so an installation may move between the two kernels.</p>
 *
 * <p>A layer is re-read whenever its file has changed, judged by its modification time and size, and served
 * from a one-entry cache otherwise. So an edit through the configuration methods, or by hand, takes effect
 * on the next decision without a restart. The three layers are read without a lock when a decision is made:
 * a file that is being written at that moment yields either the old or the new document, because every
 * write replaces the file in one step. Writes take the gateway's {@code config.lock}, see
 * {@link ConfigFileLock}.</p>
 *
 * @since 2026-12-24
 */
public final class PermissionLayers {
    /** Name of the user layer file. */
    public static final String USER_FILE = "user_permissions.yaml";

    /** Name of the session layer file. */
    public static final String SESSION_FILE = "session_permissions.yaml";

    /** Keys a user or session overlay may carry. */
    public static final Set<String> OVERLAY_KEYS = Set.of("allow_tools", "ask_tools", "deny_tools",
            "approval_overrides", "file_guard", "tools", "rules", "net_guard", "shell_guard");

    /** Keys that belong to the composed policy only and are never stored in an overlay. */
    private static final Set<String> ENGINE_ONLY_KEYS = Set.of("net_guard", "shell_guard", "defaults", "tools",
            "enabled");
    private static final List<String> LIST_KEYS = List.of("allow_tools", "ask_tools", "deny_tools");
    private static final List<Map.Entry<String, String>> LEVEL_LISTS = List.of(Map.entry("deny_tools", "deny"),
            Map.entry("ask_tools", "ask"), Map.entry("allow_tools", "allow"));
    private static final Logger LOG = LoggerFactory.getLogger(PermissionLayers.class);
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private final Path configFile;
    private final Path userFile;
    private final Path sessionsRoot;
    private final Map<String, Object> base;
    private final Map<Path, CachedLayer> cache = new ConcurrentHashMap<>();

    /**
     * Creates the layers of a session root over the built-in policy. The user layer file lies beside the
     * configuration file, the way the reference implementation keeps it in its configuration directory.
     *
     * <p>The global layer is the built-in policy with the {@code permissions} section of the configuration file
     * over it, key by key. So the shell rules the built-in policy carries stay in force on an installation whose
     * configuration file has no permission section, while a section that is there, for one the Web UI writes when
     * the user picks an access profile, wins for the keys it names.</p>
     *
     * @param paths the paths of the session root
     * @param configFile the {@code config.yaml} the instance reads
     */
    public PermissionLayers(SessionPaths paths, Path configFile) {
        this(paths, configFile, HarnessPermissionRail.builtInPermissions());
    }

    /**
     * Creates the layers over a given base policy.
     *
     * @param paths the paths of the session root
     * @param configFile the {@code config.yaml} the instance reads
     * @param base the base of the global layer, the {@code permissions} section of the configuration file over it
     */
    public PermissionLayers(SessionPaths paths, Path configFile, Map<String, Object> base) {
        this.configFile = configFile.toAbsolutePath().normalize();
        this.sessionsRoot = paths.sessionsRoot().toAbsolutePath().normalize();
        Path parent = this.configFile.getParent();
        this.userFile = parent == null ? this.configFile.resolveSibling(USER_FILE) : parent.resolve(USER_FILE);
        this.base = PermissionCompose.deepCopy(base);
    }

    /** One layer document and the stamp of the file it was read from. */
    private record CachedLayer(String stamp, Map<String, Object> layer) {
    }

    /**
     * Returns the path of the user layer file.
     *
     * @return the path of the user layer file
     */
    public Path userFile() {
        return userFile;
    }

    /**
     * Returns the path of the session layer file of a session.
     *
     * @param sessionId the session the layer belongs to
     * @return the path of the session layer file of a session
     */
    public Path sessionFile(String sessionId) {
        return sessionsRoot.resolve(requireSessionId(sessionId)).resolve(SESSION_FILE);
    }

    /**
     * Gives the effective policy of a conversation, to apply on the next tool call.
     *
     * @param sessionId the conversation; {@code null} or blank gives a policy without a session layer
     * @return the effective policy, never {@code null}
     */
    public Map<String, Object> effective(String sessionId) {
        Map<String, Object> session = sessionId == null || sessionId.isBlank() ? Map.of() : session(sessionId);
        return PermissionCompose.compose(global(), user(), session);
    }

    /**
     * Gives the global layer: the base policy with the {@code permissions} section of the configuration file
     * over it. A key of the section that names a whole value, such as {@code enabled} or {@code defaults},
     * replaces the base value; the keys that hold entries, the tool levels, the rules, the approval overrides
     * and the file guard paths, take the entries of both, the section's over the base's.
     *
     * @return the global layer, never {@code null}
     */
    public Map<String, Object> global() {
        String stamp = stampOf(configFile);
        CachedLayer cached = cache.get(configFile);
        if (cached == null || !cached.stamp().equals(stamp)) {
            cached = new CachedLayer(stamp, readDocument(configFile));
            cache.put(configFile, cached);
        }
        Map<String, Object> section = cached.layer().get("permissions") instanceof Map<?, ?> permissions
                ? PermissionCompose.deepCopy(permissions) : new LinkedHashMap<>();
        return overlayBase(base, section);
    }

    /**
     * Puts a section over a base policy, merging the keys that hold entries and replacing the others.
     *
     * @param base the base to merge over
     * @param section the section to put over the base
     * @return the base with the section put over it
     */
    static Map<String, Object> overlayBase(Map<String, Object> base, Map<String, Object> section) {
        Map<String, Object> out = PermissionCompose.deepCopy(base);
        for (Map.Entry<String, Object> entry : PermissionCompose.deepCopy(section).entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (value == null) {
                out.remove(key);
                continue;
            }
            switch (key) {
                case "tools" -> out.put(key, mergeMaps(out.get(key), value));
                case "rules", "approval_overrides" -> out.put(key, mergeLists(out.get(key), value));
                case "file_guard" -> out.put(key, mergeFileGuard(out.get(key), value));
                default -> out.put(key, value);
            }
        }
        return out;
    }

    /**
     * Merges two tool maps entry by entry; the overlay's level wins for a tool both name.
     *
     * @param base the base to merge over
     * @param overlay the overlay to merge over the base
     * @return the merged map
     */
    private static Map<String, Object> mergeMaps(Object base, Object overlay) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Object layer : new Object[] {base, overlay}) {
            if (layer instanceof Map<?, ?> map) {
                out.putAll(PermissionCompose.deepCopy(map));
            }
        }
        return out;
    }

    /**
     * Concatenates two lists of entries, the base's first; an entry the overlay names by id replaces the base's.
     *
     * @param base the base to merge over
     * @param overlay the overlay to merge over the base
     * @return the merged list, the base's entries first
     */
    private static List<Object> mergeLists(Object base, Object overlay) {
        List<Object> out = new ArrayList<>();
        Set<String> replaced = new HashSet<>();
        for (Object item : listOfMaps(overlay)) {
            if (item instanceof Map<?, ?> map && map.get("id") != null) {
                replaced.add(String.valueOf(map.get("id")));
            }
        }
        for (Object item : listOfMaps(base)) {
            if (item instanceof Map<?, ?> map && map.get("id") != null
                    && replaced.contains(String.valueOf(map.get("id")))) {
                continue;
            }
            out.add(item);
        }
        out.addAll(listOfMaps(overlay));
        return out;
    }

    /**
     * Merges two file guards; the paths of both are kept, the base's first, the other keys of the overlay win.
     *
     * @param base the base to merge over
     * @param overlay the overlay to merge over the base
     * @return the merged file guard
     */
    private static Map<String, Object> mergeFileGuard(Object base, Object overlay) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Object> paths = new ArrayList<>();
        if (base instanceof Map<?, ?> map) {
            out.putAll(PermissionCompose.deepCopy(map));
            paths.addAll(listOfMaps(map.get("paths")));
        }
        if (overlay instanceof Map<?, ?> map) {
            Map<String, Object> over = PermissionCompose.deepCopy(map);
            paths.addAll(listOfMaps(over.remove("paths")));
            out.putAll(over);
        }
        if (!paths.isEmpty()) {
            out.put("paths", paths);
        }
        return out;
    }

    /**
     * Returns the user layer.
     *
     * @return the user layer
     */
    public Map<String, Object> user() {
        return load(userFile);
    }

    /**
     * Returns the session layer of a session, or an empty layer when the session has none.
     *
     * @param sessionId the session
     * @return the session layer, or an empty layer when the session has none
     */
    public Map<String, Object> session(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? new LinkedHashMap<>() : load(sessionFile(sessionId));
    }

    /**
     * Replaces the user layer.
     *
     * @param layer the user layer to store
     */
    public void saveUser(Map<String, Object> layer) {
        write(userFile, ignored -> layer);
    }

    /**
     * Replaces the session layer of a session.
     *
     * @param sessionId the session the layer belongs to
     * @param layer the session layer to store
     */
    public void saveSession(String sessionId, Map<String, Object> layer) {
        write(sessionFile(sessionId), ignored -> layer);
    }

    /**
     * Merges an overlay into the current user layer, the way the reference implementation's
     * {@code persist_user_overlay_from_effective} does.
     *
     * @param overlay the overlay to merge
     */
    public void mergeUserOverlay(Map<String, Object> overlay) {
        write(userFile, current -> mergeOverlay(current, overlay, false));
    }

    /**
     * Merges an overlay into the current session layer. A session layer never keeps {@code ask} or
     * {@code deny} lists or the {@code enabled} key.
     *
     * @param sessionId the session
     * @param overlay the overlay to merge
     */
    public void mergeSessionOverlay(String sessionId, Map<String, Object> overlay) {
        write(sessionFile(sessionId), current -> mergeOverlay(current, overlay, true));
    }

    /**
     * Puts one tool at one level in the user layer, keeping it in exactly one of the three lists.
     *
     * @param tool the tool name
     * @param level {@code allow}, {@code ask} or {@code deny}
     * @return whether an {@code allow} entry of the user layer was removed
     */
    public boolean setUserToolLevel(String tool, String level) {
        requireLevel(level);
        boolean[] removedAllow = new boolean[1];
        write(userFile, layer -> {
            removedAllow[0] = setToolLevel(layer, tool, level);
            return layer;
        });
        return removedAllow[0];
    }

    /**
     * Removes a remembered {@code allow} of one tool from every session layer that has one.
     *
     * @param tool the tool name
     * @return the ids of the sessions whose layer changed, sorted
     */
    public List<String> dropSessionAllows(String tool) {
        List<String> changed = new ArrayList<>();
        for (String sessionId : sessionIdsWithLayer()) {
            Path file = sessionFile(sessionId);
            boolean[] dropped = new boolean[1];
            write(file, layer -> {
                dropped[0] = dropSessionAllow(layer, tool);
                // Nothing to write when the layer does not remember the tool.
                return dropped[0] ? layer : null;
            });
            if (dropped[0]) {
                changed.add(sessionId);
            }
        }
        return changed;
    }

    /**
     * Returns the ids of the sessions that have a session layer, sorted.
     *
     * @return the ids of the sessions that have a session layer, sorted
     */
    public List<String> sessionIdsWithLayer() {
        if (!Files.isDirectory(sessionsRoot)) {
            return List.of();
        }
        try (var children = Files.list(sessionsRoot)) {
            return children.filter(Files::isDirectory)
                    .filter(directory -> Files.isRegularFile(directory.resolve(SESSION_FILE)))
                    .map(directory -> directory.getFileName().toString()).sorted().toList();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * The overlay one layer adds over the layers below it: what a composed policy holds beyond them.
     *
     * @param effective the composed policy
     * @param isSession {@code true} for the session overlay, {@code false} for the user overlay
     * @return the overlay, possibly empty
     */
    public Map<String, Object> overlayFromEffective(Map<String, Object> effective, boolean isSession) {
        Map<String, Object> global = global();
        Map<String, Object> user = isSession ? user() : Map.of();
        Set<String> baseAllow = new HashSet<>(PermissionCompose.namesAtLevel(global, "allow"));
        baseAllow.addAll(PermissionCompose.namesAtLevel(user, "allow"));
        Set<String> baseOverrides = new HashSet<>();
        for (Map<String, Object> layer : List.of(global, user)) {
            baseOverrides.addAll(overrideKeys(layer.get("approval_overrides")));
        }
        Set<String> basePathKeys = new HashSet<>(pathKeys(global));
        basePathKeys.addAll(pathKeys(user));

        Map<String, Object> out = new LinkedHashMap<>();
        List<String> sourceAllow = PermissionCompose.namesAtLevel(effective, "allow");
        Set<String> allowSet = new HashSet<>(sourceAllow);
        List<String> allow = new ArrayList<>(sourceAllow);
        allow.removeAll(baseAllow);
        putIfNotEmpty(out, "allow_tools", allow);
        if (!isSession) {
            Set<String> baseAsk = new HashSet<>(PermissionCompose.namesAtLevel(global, "ask"));
            Set<String> baseDeny = new HashSet<>(PermissionCompose.namesAtLevel(global, "deny"));
            List<String> ask = new ArrayList<>(PermissionCompose.namesAtLevel(effective, "ask"));
            ask.removeIf(name -> baseAsk.contains(name) || allowSet.contains(name));
            List<String> deny = new ArrayList<>(PermissionCompose.namesAtLevel(effective, "deny"));
            deny.removeIf(name -> baseDeny.contains(name) || allowSet.contains(name));
            putIfNotEmpty(out, "ask_tools", ask);
            putIfNotEmpty(out, "deny_tools", deny);
        }
        List<Object> overrides = new ArrayList<>();
        for (Object item : listOfMaps(effective.get("approval_overrides"))) {
            if (item instanceof Map<?, ?> map && !baseOverrides.contains(overrideKey(map))) {
                overrides.add(PermissionCompose.deepCopy(map));
            }
        }
        putIfNotEmpty(out, "approval_overrides", overrides);
        List<Object> paths = new ArrayList<>();
        for (Object item : listOfMaps(effective.get("file_guard") instanceof Map<?, ?> guard
                ? guard.get("paths") : null)) {
            if (item instanceof Map<?, ?> map && !"builtin".equals(map.get("layer"))
                    && !basePathKeys.contains(pathKey(map))) {
                paths.add(PermissionCompose.deepCopy(map));
            }
        }
        putIfNotEmpty(out, "file_guard", paths.isEmpty() ? List.of() : Map.of("paths", paths));
        return out;
    }

    /**
     * Forgets every layer read so far; the next access reads the files again.
     */
    public void invalidate() {
        cache.clear();
    }

    /**
     * Merges an overlay over a stored layer, dropping the keys the stored layer must not keep.
     *
     * @param current the layer as it is stored now, without the keys a stored layer must not keep
     * @param overlay the overlay to put over the stored layer
     * @param isSession {@code true} for the session layer, {@code false} for the user layer
     * @return the layer that results, ready to store
     */
    static Map<String, Object> mergeOverlay(Map<String, Object> current, Map<String, Object> overlay, boolean isSession) {
        Map<String, Object> out = new LinkedHashMap<>(current);
        for (String key : ENGINE_ONLY_KEYS) {
            out.remove(key);
        }
        for (String key : LIST_KEYS) {
            out.remove(key);
        }
        out.remove("approval_overrides");
        if (out.get("file_guard") instanceof Map<?, ?> guard) {
            Map<String, Object> kept = PermissionCompose.deepCopy(guard);
            kept.remove("paths");
            if (kept.isEmpty()) {
                out.remove("file_guard");
            } else {
                out.put("file_guard", kept);
            }
        }
        out.putAll(PermissionCompose.deepCopy(overlay));
        if (isSession) {
            out.remove("deny_tools");
            out.remove("ask_tools");
            out.remove("enabled");
        }
        return out;
    }

    /**
     * Keeps the tool in exactly one level list and tells whether an {@code allow} entry was removed.
     *
     * @param layer the layer to change
     * @param tool the name of the tool
     * @param level the level to set, one of {@code allow}, {@code ask} and {@code deny}
     * @return whether a remembered {@code allow} of the tool was removed
     */
    static boolean setToolLevel(Map<String, Object> layer, String tool, String level) {
        boolean hasRemovedAllow = PermissionCompose.stringList(layer.get("allow_tools")).contains(tool)
                && !"allow".equals(level);
        for (Map.Entry<String, String> entry : LEVEL_LISTS) {
            List<String> kept = new ArrayList<>(PermissionCompose.stringList(layer.get(entry.getKey())));
            kept.removeIf(name -> name.strip().equals(tool));
            if (entry.getValue().equals(level)) {
                kept.add(tool);
            }
            if (kept.isEmpty()) {
                layer.remove(entry.getKey());
            } else {
                layer.put(entry.getKey(), kept);
            }
        }
        removeToolEntries(layer, tool, null);
        return hasRemovedAllow;
    }

    /**
     * Removes a remembered {@code allow} of one tool from a session layer and tells whether something changed.
     *
     * @param layer the session layer to change
     * @param tool the name of the tool
     * @return whether a remembered {@code allow} was removed from the layer
     */
    static boolean dropSessionAllow(Map<String, Object> layer, String tool) {
        boolean isChanged = false;
        List<String> allowed = PermissionCompose.stringList(layer.get("allow_tools"));
        if (allowed.contains(tool)) {
            List<String> kept = new ArrayList<>(allowed);
            kept.removeIf(name -> name.strip().equals(tool));
            if (kept.isEmpty()) {
                layer.remove("allow_tools");
            } else {
                layer.put("allow_tools", kept);
            }
            isChanged = true;
        }
        return removeToolEntries(layer, tool, "allow") || isChanged;
    }

    /**
     * Removes the approval overrides that name one tool, the way the reference implementation's
     * {@code _strip_tool_overrides} does. An override that names the tool alone is dropped; an override
     * shared with other tools keeps its other names and loses this one.
     *
     * @param layer the layer
     * @param tool the tool name
     * @return how many overrides named the tool
     */
    static int stripToolOverrides(Map<String, Object> layer, String tool) {
        if (!(layer.get("approval_overrides") instanceof List<?> overrides)) {
            return 0;
        }
        List<Object> kept = new ArrayList<>();
        int removed = 0;
        for (Object item : overrides) {
            List<String> names = item instanceof Map<?, ?> map
                ? PermissionCompose.stringList(map.get("tools")) : null;
            if (names == null || !names.contains(tool)) {
                kept.add(item);
                continue;
            }
            removed++;
            List<String> rest = new ArrayList<>(names);
            rest.removeIf(name -> name.equals(tool));
            if (rest.isEmpty()) {
                continue;
            }
            Map<String, Object> updated = item instanceof Map<?, ?> map ? PermissionCompose.deepCopy(map)
                    : new LinkedHashMap<>();
            updated.put("tools", rest);
            kept.add(updated);
        }
        if (removed > 0) {
            if (kept.isEmpty()) {
                layer.remove("approval_overrides");
            } else {
                layer.put("approval_overrides", kept);
            }
        }
        return removed;
    }

    /**
     * Sets one tool at one level in the user layer and, at {@code ask}, revokes what was remembered for it:
     * the user and session {@code allow_tools} entries and the approval overrides that name the tool.
     *
     * @param tool the tool name
     * @param level {@code allow}, {@code ask} or {@code deny}
     * @return the tool, its level, the level the global and user layers compose to, and the three revoke counts
     */
    public Map<String, Object> updateUserToolLevel(String tool, String level) {
        requireLevel(level);
        int userAllow = setUserToolLevel(tool, level) ? 1 : 0;
        int sessionAllow = 0;
        int approvalOverrides = 0;
        if ("ask".equals(level)) {
            int[] overrides = new int[1];
            write(userFile, layer -> {
                overrides[0] = stripToolOverrides(layer, tool);
                return overrides[0] > 0 ? layer : null;
            });
            approvalOverrides = overrides[0];
            int total = overrides[0];
            for (String sessionId : sessionIdsWithLayer()) {
                Path file = sessionFile(sessionId);
                int[] sessionOverrides = new int[1];
                boolean[] dropped = new boolean[1];
                write(file, layer -> {
                    sessionOverrides[0] = stripToolOverrides(layer, tool);
                    dropped[0] = dropSessionAllow(layer, tool);
                    return sessionOverrides[0] > 0 || dropped[0] ? layer : null;
                });
                total += sessionOverrides[0];
                if (dropped[0]) {
                    sessionAllow++;
                }
            }
            approvalOverrides = total;
        }
        Map<String, Object> revoked = new LinkedHashMap<>();
        revoked.put("user_allow", userAllow);
        revoked.put("session_allow", sessionAllow);
        revoked.put("approval_overrides", approvalOverrides);
        Map<String, Object> effective = PermissionCompose.compose(global(), user(), Map.of());
        Object effectiveLevel = effective.get("tools") instanceof Map<?, ?> tools ? tools.get(tool) : null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", tool);
        result.put("level", level);
        result.put("effective_level", effectiveLevel instanceof String text ? text : null);
        result.put("revoked", revoked);
        return result;
    }

    /**
     * Removes the entries of one tool from the {@code tools} map of a layer.
     *
     * @param layer the layer
     * @param tool the tool name
     * @param onlyLevel remove only entries at this level, or {@code null} for every entry of the tool
     * @return whether an entry was removed
     */
    private static boolean removeToolEntries(Map<String, Object> layer, String tool, String onlyLevel) {
        if (!(layer.get("tools") instanceof Map<?, ?> tools)) {
            return false;
        }
        // The map is copied before it is changed: a caller may hand in an unmodifiable one.
        Map<String, Object> kept = PermissionCompose.deepCopy(tools);
        boolean isChanged = false;
        for (String key : new ArrayList<>(kept.keySet())) {
            boolean isAtLevel = onlyLevel == null || onlyLevel.equals(PermissionCompose.scalarLevel(kept.get(key)));
            if (key.strip().equals(tool) && isAtLevel) {
                kept.remove(key);
                isChanged = true;
            }
        }
        if (isChanged) {
            if (kept.isEmpty()) {
                layer.remove("tools");
            } else {
                layer.put("tools", kept);
            }
        }
        return isChanged;
    }

    private static void putIfNotEmpty(Map<String, Object> out, String key, Object value) {
        if (value instanceof Map<?, ?> map && map.isEmpty()) {
            return;
        }
        if (value instanceof List<?> list && list.isEmpty()) {
            return;
        }
        out.put(key, value);
    }

    private static List<?> listOfMaps(Object raw) {
        return raw instanceof List<?> list ? list : List.of();
    }

    private static Set<String> overrideKeys(Object raw) {
        Set<String> keys = new HashSet<>();
        for (Object item : listOfMaps(raw)) {
            if (item instanceof Map<?, ?> map) {
                keys.add(overrideKey(map));
            }
        }
        return keys;
    }

    /**
     * A rule is identified by what it matches, or by its id when it matches nothing specific.
     *
     * @param item one entry of a list
     * @return the key of the approval override, or {@code null} when it has none
     */
    private static String overrideKey(Map<?, ?> item) {
        String tools = String.join(",", PermissionCompose.stringList(item.get("tools")).stream().sorted().toList());
        String matchType = text(item.get("match_type")).toLowerCase(Locale.ROOT);
        String pattern = text(item.get("pattern"));
        String action = text(item.get("action")).toLowerCase(Locale.ROOT);
        if (!tools.isEmpty() || !matchType.isEmpty() || !pattern.isEmpty()) {
            return "signature:" + tools + "|" + matchType + "|" + pattern + "|" + action;
        }
        return "id:" + text(item.get("id"));
    }

    private static Set<String> pathKeys(Map<String, Object> layer) {
        Set<String> keys = new HashSet<>();
        for (Object item : listOfMaps(layer.get("file_guard") instanceof Map<?, ?> guard ? guard.get("paths") : null)) {
            if (item instanceof Map<?, ?> map) {
                keys.add(pathKey(map));
            }
        }
        return keys;
    }

    private static String pathKey(Map<?, ?> item) {
        String path = text(item.get("path")).replace('\\', '/').replaceAll("/+$", "").toLowerCase(Locale.ROOT);
        String match = text(item.get("match")).toLowerCase(Locale.ROOT);
        return path + "|" + (match.isEmpty() ? "prefix" : match);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static void requireLevel(String level) {
        if (level == null || !PermissionCompose.TOOL_LEVELS.contains(level)) {
            throw new IllegalArgumentException("level must be allow, ask, or deny");
        }
    }

    /**
     * The session id as a directory name; an id that would leave the session root is refused.
     *
     * @param sessionId the session the layer belongs to
     * @return the session id as a directory name
     */
    private static String requireSessionId(String sessionId) {
        String id = sessionId == null ? "" : sessionId.strip();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("session_id is required");
        }
        Path resolved = Path.of(id);
        if (resolved.isAbsolute() || id.contains("/") || id.contains("\\") || id.contains("..") || ".".equals(id)
                || resolved.getNameCount() != 1) {
            throw new IllegalArgumentException("session_id must name one directory: " + sessionId);
        }
        return id;
    }

    /**
     * Reads a layer, from the cache while its file has not changed.
     *
     * @param file the layer file to read
     * @return the layer read from the file
     */
    private Map<String, Object> load(Path file) {
        String stamp = stampOf(file);
        CachedLayer cached = cache.get(file);
        if (cached != null && cached.stamp().equals(stamp)) {
            return cached.layer();
        }
        Map<String, Object> layer = asPermissionsSection(readDocument(file));
        cache.put(file, new CachedLayer(stamp, layer));
        return layer;
    }

    /**
     * Reads a document as it is, without unwrapping a {@code permissions} section.
     *
     * @param file the layer file to read
     * @return the document as it is
     */
    private static Map<String, Object> readDocument(Path file) {
        if (!Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return new LinkedHashMap<>();
            }
            return YAML.readValue(text, new TypeReference<Map<String, Object>>() { });
        } catch (IOException | RuntimeException error) {
            LOG.warn("permission layer cannot be read, it counts as empty: {}: {}", file, error.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /**
     * Reads a layer file as a layer, unwrapping a {@code permissions} section when the document has one.
     *
     * @param file the layer file to read
     * @return the layer, with a {@code permissions} section unwrapped when there is one
     */
    private static Map<String, Object> readLayer(Path file) {
        return asPermissionsSection(readDocument(file));
    }

    /**
     * A document may wrap its keys in a {@code permissions} section, the way the configuration file does.
     *
     * @param document the document read from a layer file
     * @return the content of the {@code permissions} section, or the document itself
     */
    private static Map<String, Object> asPermissionsSection(Map<String, Object> document) {
        if (document == null) {
            return new LinkedHashMap<>();
        }
        if (document.get("permissions") instanceof Map<?, ?> inner
                && OVERLAY_KEYS.stream().noneMatch(document::containsKey)) {
            return PermissionCompose.deepCopy(inner);
        }
        return PermissionCompose.deepCopy(document);
    }

    /**
     * A missing file has its own stamp, so that creating it is seen as a change.
     *
     * @param file the layer file to read
     * @return the stamp of the file
     */
    private static String stampOf(Path file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return attributes.lastModifiedTime().toMillis() + ":" + attributes.size();
        } catch (IOException | RuntimeException missing) {
            return "missing";
        }
    }

    /**
     * Changes one layer file under {@code config.lock}. The change receives the file as it is now, not the
     * cached copy, and returns the layer to store; {@code null} leaves the file as it is.
     *
     * @param file the layer file to change
     * @param change the change to apply to the file as it is now
     */
    private void write(Path file, UnaryOperator<Map<String, Object>> change) {
        ConfigFileLock.withLock(userFile.getParent(), () -> {
            Map<String, Object> layer = change.apply(readLayer(file));
            if (layer == null) {
                return null;
            }
            writeAtomically(file, dump(layer));
            cache.remove(file);
            return null;
        });
    }

    private static String dump(Map<String, Object> layer) {
        try {
            return YAML.writeValueAsString(layer);
        } catch (IOException error) {
            throw new UncheckedIOException("permission layer cannot be written", error);
        }
    }

    private static void writeAtomically(Path file, String text) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path temporary = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
            boolean isMoved = false;
            try {
                Files.writeString(temporary, text, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
                isMoved = true;
            } finally {
                if (!isMoved) {
                    Files.deleteIfExists(temporary);
                }
            }
        } catch (IOException error) {
            throw new UncheckedIOException("permission layer cannot be written: " + file, error);
        }
    }
}
