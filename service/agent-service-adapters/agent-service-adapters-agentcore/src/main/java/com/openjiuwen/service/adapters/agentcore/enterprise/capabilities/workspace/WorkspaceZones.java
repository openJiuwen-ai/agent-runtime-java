/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The zone a path of a tenant profile belongs to, and whether the workspace interface may delete it (port of
 * the Python {@code zones.py}).
 *
 * <p>A path is relative to the tenant profile directory, the one that holds {@code agent/}. The longest
 * matching prefix rule decides the zone. Three zones can be deleted through the interface: the session
 * workspaces, the session todo directories and the artifacts (uploads, received files, prompt attachments
 * and the chat uploads of a session). Everything else stays, whatever a request asks for.
 *
 * @since 2026-12-23
 */
public final class WorkspaceZones {

    /** The zones, with the names the gateway and the web console expect. */
    public enum Zone {
        /** {@code agent/workspace/projects/} */
        SESSION_WORKSPACE("session_workspace"),
        /** {@code agent/workspace/todo/} */
        SESSION_TODO("session_todo"),
        /** The session files under the sessions directory, except the chat uploads. */
        SESSION_META("session_meta"),
        /** {@code agent/workspace/skills/} */
        SKILLS("skills"),
        /** The role files directly under {@code agent/workspace/}. */
        ROLE_MD("role_md"),
        /** The memory directories under {@code agent/workspace/}. */
        MEMORY("memory"),
        /** The runtime directories under {@code agent/workspace/}. */
        RUNTIME("runtime"),
        /** The upload and attachment directories. */
        ARTIFACT("artifact"),
        /** Everything that no rule names. */
        OTHER("other");

        private final String wireName;

        Zone(String wireName) {
            this.wireName = wireName;
        }

        /**
         * Returns the name the gateway and the web console expect.
         *
         * @return the name the gateway and the web console expect
         */
        public String wireName() {
            return wireName;
        }
    }

    /** Default name of the directory that holds the sessions of a tenant. */
    public static final String DEFAULT_SESSIONS_DIRECTORY = "sessions-java";

    private static final Set<Zone> DELETABLE = Set.of(Zone.SESSION_WORKSPACE, Zone.SESSION_TODO, Zone.ARTIFACT);
    private static final Set<String> ROLE_MD_NAMES = Set.of("AGENT.md", "SOUL.md", "IDENTITY.md", "USER.md");
    private static final List<Map.Entry<String, Zone>> PREFIX_RULES = List.of(
            Map.entry("agent/workspace/projects/", Zone.SESSION_WORKSPACE),
            Map.entry("agent/workspace/todo/", Zone.SESSION_TODO),
            Map.entry("agent/sessions/", Zone.SESSION_META),
            Map.entry("agent/workspace/skills/", Zone.SKILLS),
            Map.entry("agent/workspace/memory/", Zone.MEMORY),
            Map.entry("agent/workspace/coding_memory/", Zone.MEMORY),
            Map.entry("agent/workspace/context/", Zone.MEMORY),
            Map.entry("agent/workspace/agents/", Zone.RUNTIME),
            Map.entry("agent/workspace/extensions/", Zone.RUNTIME),
            Map.entry("agent/workspace/messages/", Zone.RUNTIME),
            Map.entry("agent/workspace/prompt_attachment/", Zone.ARTIFACT),
            Map.entry("agent/workspace/received_files/", Zone.ARTIFACT),
            Map.entry("agent/workspace/uploads/", Zone.ARTIFACT));

    private final String sessionsDirectory;

    /**
     * Creates the rules for a profile whose sessions live in {@link #DEFAULT_SESSIONS_DIRECTORY}.
     */
    public WorkspaceZones() {
        this(DEFAULT_SESSIONS_DIRECTORY);
    }

    /**
     * Creates the rules for a profile whose sessions live in a directory of another name.
     *
     * @param sessionsDirectory name of the sessions directory under {@code agent/}
     */
    public WorkspaceZones(String sessionsDirectory) {
        this.sessionsDirectory = sessionsDirectory;
    }

    /**
     * Normalizes a path a request sent: separators become slashes, and {@code ./} and empty parts are
     * dropped.
     *
     * @param relativePath the path as the request sent it, may be {@code null}
     * @return the normalized path, empty for the profile directory itself
     * @throws IllegalArgumentException when the path is absolute, drive-qualified, contains {@code ..} or a
     *                                  NUL character
     */
    public static String normalizeRelativePath(String relativePath) {
        String raw = relativePath == null ? "" : relativePath.strip().replace('\\', '/');
        if (raw.isEmpty() || raw.equals(".") || raw.equals("./")) {
            return "";
        }
        if (raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("path_traversal");
        }
        if (raw.startsWith("/")) {
            throw new IllegalArgumentException("absolute_path");
        }
        if (raw.length() >= 2 && Character.isLetter(raw.charAt(0)) && raw.charAt(1) == ':') {
            throw new IllegalArgumentException("absolute_path");
        }
        List<String> parts = new ArrayList<>();
        for (String part : raw.split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                throw new IllegalArgumentException("path_traversal");
            }
            parts.add(part);
        }
        return String.join("/", parts);
    }

    /**
     * Classifies a path.
     *
     * @param relativePath the path relative to the tenant profile directory
     * @return the zone; {@link Zone#OTHER} for the profile directory itself
     * @throws IllegalArgumentException when the path is not a valid relative path
     */
    public Zone classify(String relativePath) {
        String path = normalizeRelativePath(relativePath);
        if (path.isEmpty()) {
            return Zone.OTHER;
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        String parent = path.lastIndexOf('/') < 0 ? "" : path.substring(0, path.lastIndexOf('/'));
        if (ROLE_MD_NAMES.contains(name) && parent.equals("agent/workspace")) {
            return Zone.ROLE_MD;
        }
        // The chat uploads of a session are artifacts and can be deleted; the rest of the session
        // directory holds session metadata and cannot.
        if (isSessionChatUploads(path)) {
            return Zone.ARTIFACT;
        }
        Zone best = null;
        int bestLength = -1;
        for (Map.Entry<String, Zone> rule : PREFIX_RULES) {
            String prefix = rule.getKey().equals("agent/sessions/")
                    ? "agent/" + sessionsDirectory + "/" : rule.getKey();
            if (path.equals(prefix.substring(0, prefix.length() - 1)) || path.startsWith(prefix)) {
                if (prefix.length() > bestLength) {
                    best = rule.getValue();
                    bestLength = prefix.length();
                }
            }
        }
        return best == null ? Zone.OTHER : best;
    }

    /**
     * Reports whether the workspace interface may delete a path.
     *
     * @param relativePath the path relative to the tenant profile directory
     * @return whether the path belongs to a deletable zone
     */
    public boolean isDeletable(String relativePath) {
        return DELETABLE.contains(classify(relativePath));
    }

    /**
     * {@code agent/<sessions>/<session id>/uploads} and everything below it.
     *
     * @param path a workspace-relative path
     * @return whether the path is below a session's chat uploads directory
     */
    private boolean isSessionChatUploads(String path) {
        String[] parts = path.split("/");
        if (parts.length < 4 || !parts[0].equals("agent") || !parts[1].equals(sessionsDirectory)
                || !parts[3].equals("uploads")) {
            return false;
        }
        String sessionId = parts[2];
        return !sessionId.isEmpty() && !sessionId.equals(".") && !sessionId.equals("..");
    }
}
