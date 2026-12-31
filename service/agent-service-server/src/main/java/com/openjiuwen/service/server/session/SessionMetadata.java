/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent metadata of one session, in the shape Python 0.2.5 writes.
 *
 * <p>All 21 fields are kept so the file format stays compatible, although phase one only writes the ones the
 * agent mode uses. {@code permissionSelection} is an addition of this implementation: it is written only after
 * the first {@code session.permission.set}, and a file without the key reads as "no selection recorded".
 * {@code sessionEquipment} is optional in the same way and written by the first turn that carried a selection.
 * Records are immutable; every {@code with*} method returns a copy.
 *
 * @param sessionId directory name and public identifier
 * @param channelId ingress the session was created on
 * @param userId owner, empty for the anonymous user
 * @param title display title, derived from the first user message when absent
 * @param mode {@code agent} in phase one
 * @param workMode {@code work} or {@code code}
 * @param model model name bound to the session, empty when none
 * @param projectId {@code default} in phase one
 * @param projectDir reserved
 * @param status {@code active} in phase one
 * @param messageCount number of history records
 * @param createdAt ISO 8601 creation time
 * @param updatedAt ISO 8601 last modification time
 * @param lastMessageAt epoch seconds of the newest record
 * @param lastUserMessageAt epoch seconds of the newest user record
 * @param isProcessing whether a chat request is running
 * @param isPinned reserved
 * @param pinOrder reserved
 * @param cronId id of the scheduled task that owns the session, empty for ordinary sessions
 * @param teamName reserved
 * @param teamTemplateId reserved
 * @param permissionSelection permission profile chosen for the session, or {@code null} before the first
 *                           {@code session.permission.set}
 * @param runtimeStateRevision version of the session's execution state, {@code 0} until the first turn is
 *                             accepted; the WebUI only accepts a {@code chat.processing_status} frame that
 *                             carries a higher version than the one it applied last
 * @param sessionEquipment what the user switched on for the session, or {@code null} before the first turn that
 *                         carried a selection
 * @since 2026-12-18
 */
public record SessionMetadata(String sessionId, String channelId, String userId, String title, String mode,
        String workMode, String model, String projectId, String projectDir, String status, int messageCount,
        String createdAt, String updatedAt, double lastMessageAt, double lastUserMessageAt, boolean isProcessing,
        boolean isPinned, int pinOrder, String cronId, String teamName, String teamTemplateId,
        PermissionSelection permissionSelection, long runtimeStateRevision, SessionEquipment sessionEquipment) {
    /**
     * Creates the metadata of a session without a recorded equipment.
     *
     * @param sessionId the identifier of the session
     * @param channelId the channel the session was opened on
     * @param userId the user the session belongs to
     * @param title the title of the session
     * @param mode the mode of the session
     * @param workMode the work mode of the session
     * @param model the model the session uses
     * @param projectId the project the session is bound to
     * @param projectDir the directory of the project the session is bound to
     * @param status the status of the session
     * @param messageCount the number of messages of the session
     * @param createdAt the stamp of the creation of the session
     * @param updatedAt the stamp of the last change of the session
     * @param lastMessageAt the stamp of the last message of the session
     * @param lastUserMessageAt the stamp of the last user message of the session
     * @param isProcessing whether a turn of the session is running
     * @param isPinned whether the session is pinned
     * @param pinOrder the position of the session among the pinned ones
     * @param cronId the identifier of the schedule that drives the session, may be {@code null}
     * @param teamName the name of the team the session belongs to, may be {@code null}
     * @param teamTemplateId the identifier of the template the team was made from, may be {@code null}
     * @param permissionSelection the permission profile the session selected
     * @param runtimeStateRevision the revision of the runtime state of the session
     */
    public SessionMetadata(String sessionId, String channelId, String userId, String title, String mode,
            String workMode, String model, String projectId, String projectDir, String status, int messageCount,
            String createdAt, String updatedAt, double lastMessageAt, double lastUserMessageAt, boolean isProcessing,
            boolean isPinned, int pinOrder, String cronId, String teamName, String teamTemplateId,
            PermissionSelection permissionSelection, long runtimeStateRevision) {
        this(sessionId, channelId, userId, title, mode, workMode, model, projectId, projectDir, status, messageCount,
                createdAt, updatedAt, lastMessageAt, lastUserMessageAt, isProcessing, isPinned, pinOrder, cronId,
                teamName, teamTemplateId, permissionSelection, runtimeStateRevision, null);
    }

    /** Key of the execution state version in the metadata file and in {@code chat.processing_status} frames. */
    public static final String KEY_RUNTIME_STATE_REVISION = "runtime_state_revision";

    /**
     * Permission profile a user chose for one session, and the revision that choice has reached.
     *
     * <p>The key names are the ones Python 0.2.5 writes. {@code revision} starts at 1 with the first
     * {@code session.permission.set}; a session that never had a {@code set} carries no selection at all.
     *
     * @param profile {@code default} or {@code full_access} in phase one
     * @param revision 1 for the first stored choice, then incremented by every change
     * @since 2026-12-21
     */
    public record PermissionSelection(String profile, int revision) {
        /** Profile that applies the built-in permission policy: the shell tool asks, the other tools run. */
        public static final String PROFILE_DEFAULT = "default";

        /** Profile that runs every tool without asking the user. */
        public static final String PROFILE_FULL_ACCESS = "full_access";

        /** Key of the selection in the metadata file and in the answers of the permission RPCs. */
        public static final String KEY = "permission_selection";

        /**
         * Creates a selection.
         *
         * @param profile the permission profile
         * @param revision the revision, must be positive
         * @throws IllegalArgumentException when the revision is not positive
         */
        public PermissionSelection {
            if (revision <= 0) {
                throw new IllegalArgumentException("permission revision must be positive: " + revision);
            }
        }

        /**
         * Converts to the JSON shape shared with Python 0.2.5.
         *
         * @return a mutable map ready for serialization
         */
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("profile", profile);
            out.put("revision", revision);
            return out;
        }

        /**
         * Parses the selection written by this implementation or by Python 0.2.5. A map without a readable
         * profile or revision is treated as no selection.
         *
         * @param value the persisted map, may be {@code null}
         * @return the selection, or {@code null}
         */
        public static PermissionSelection fromMap(Object value) {
            if (!(value instanceof Map<?, ?> values)) {
                return null;
            }
            String profile = string(values.get("profile"));
            int revision = integer(values.get("revision"), 0);
            return profile.isEmpty() || revision <= 0 ? null : new PermissionSelection(profile, revision);
        }
    }

    /**
     * What a user switched on for one session, in the shape Python 0.2.5 writes.
     *
     * <p>Every list is stored as the client sent it, trimmed and without duplicates. An equipment with empty lists is
     * not the same as no equipment: it records that the user switched everything off. Only {@code mcp} has an effect in
     * this implementation; the other fields are kept so that the WebUI can restore its switches.
     *
     * @param agentTemplateName expert template, empty when none
     * @param pluginNames plugin packages
     * @param mcp MCP servers the turns of the session use
     * @param presetMcpApplied enterprise presets the client has already applied
     * @since 2026-12-23
     */
    public record SessionEquipment(String agentTemplateName, List<String> pluginNames, List<String> mcp,
            List<String> presetMcpApplied) {
        /** Key of the equipment in the metadata file and in the session answers. */
        public static final String KEY = "session_equipment";

        /** Key of the expert template, here and in {@code chat.send}. */
        public static final String KEY_AGENT_TEMPLATE_NAME = "agent_template_name";

        /** Key of the plugin packages, here and in {@code chat.send}. */
        public static final String KEY_PLUGIN_NAMES = "plugin_names";

        /** Key of the MCP servers, here and in {@code chat.send}. */
        public static final String KEY_MCP = "mcp";

        /** Key of the applied presets, here and in {@code chat.send}. */
        public static final String KEY_PRESET_MCP_APPLIED = "preset_mcp_applied";

        /** Equipment of a session that uses nothing. */
        public static final SessionEquipment EMPTY = new SessionEquipment("", List.of(), List.of(), List.of());

        /**
         * Trims the names and drops blanks and duplicates, keeping the order.
         */
        public SessionEquipment {
            agentTemplateName = string(agentTemplateName);
            pluginNames = names(pluginNames);
            mcp = names(mcp);
            presetMcpApplied = names(presetMcpApplied);
        }

        /**
         * Converts to the JSON shape shared with Python 0.2.5. All four keys are always present.
         *
         * @return a mutable map ready for serialization
         */
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(KEY_AGENT_TEMPLATE_NAME, agentTemplateName);
            out.put(KEY_PLUGIN_NAMES, pluginNames);
            out.put(KEY_MCP, mcp);
            out.put(KEY_PRESET_MCP_APPLIED, presetMcpApplied);
            return out;
        }

        /**
         * Parses the equipment written by this implementation or by Python 0.2.5. A field of the wrong type reads as
         * empty.
         *
         * @param value the persisted map, may be {@code null}
         * @return the equipment, or {@code null} when none is recorded
         */
        public static SessionEquipment fromMap(Object value) {
            if (!(value instanceof Map<?, ?> values)) {
                return null;
            }
            return new SessionEquipment(values.get(KEY_AGENT_TEMPLATE_NAME) instanceof String name ? name : "",
                    names(values.get(KEY_PLUGIN_NAMES)), names(values.get(KEY_MCP)),
                    names(values.get(KEY_PRESET_MCP_APPLIED)));
        }

        private static List<String> names(Object value) {
            if (!(value instanceof List<?> items)) {
                return List.of();
            }
            return items.stream().filter(String.class::isInstance).map(SessionMetadata::string)
                    .filter(name -> !name.isEmpty()).distinct().toList();
        }
    }

    private static final int SCHEMA_VERSION = 1;
    private static final int TITLE_MAX_LENGTH = 100;
    private static final int RENAME_MAX_LENGTH = 200;

    /**
     * Creates the initial metadata of a new session.
     *
     * @param sessionId the session identifier
     * @param request the creation request
     * @return metadata with zero messages and the startup timestamp
     */
    public static SessionMetadata create(String sessionId, SessionCreateRequest request) {
        Instant now = Instant.now();
        double epoch = now.toEpochMilli() / 1000.0D;
        return new SessionMetadata(sessionId, request.channelId(), request.userId(), request.title(),
                request.mode(), request.workMode(), request.model(), request.projectId(), request.projectDir(),
                "active", 0, now.toString(), now.toString(), epoch, epoch, false, false, 0, request.cronId(), "", "",
                null, 0L);
    }

    /**
     * Copy with a changed pin state; pinning never touches last-message timestamps.
     *
     * @param isValue whether the session is pinned
     * @param order position among pinned sessions, 0 when unpinned
     * @return the copy
     */
    public SessionMetadata withPinned(boolean isValue, int order) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model, projectId,
                projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt, lastUserMessageAt,
                isProcessing, isValue, isValue ? Math.max(1, order) : 0, cronId, teamName, teamTemplateId,
                permissionSelection, runtimeStateRevision, sessionEquipment);
    }

    /**
     * Copy with a new processing flag and a refreshed update time. Accepting a turn advances the execution
     * state version, so that the frame which ends the turn carries a version the WebUI has not applied yet.
     *
     * @param isValue whether a request is running
     * @return the copy
     */
    public SessionMetadata withProcessing(boolean isValue) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model, projectId,
                projectDir, isValue ? "active" : status, messageCount, createdAt, now.toString(), lastMessageAt,
                lastUserMessageAt, isValue, isPinned, pinOrder, cronId, teamName, teamTemplateId, permissionSelection,
                isValue ? runtimeStateRevision + 1 : runtimeStateRevision, sessionEquipment);
    }

    /**
     * Copy after one history record was appended: the counter grows and the activity timestamps move.
     *
     * @param record the appended record
     * @return the copy
     */
    public SessionMetadata afterHistoryRecord(HistoryRecord record) {
        Instant now = Instant.now();
        double messageAt = record.timestamp() > 0 ? record.timestamp() : now.toEpochMilli() / 1000.0D;
        double userAt = "user".equals(record.role()) ? messageAt : lastUserMessageAt;
        String nextTitle = title;
        if ((nextTitle == null || nextTitle.isBlank()) && "user".equals(record.role())) {
            String candidate = record.content().replace('\n', ' ').strip();
            nextTitle = candidate.length() > TITLE_MAX_LENGTH ? candidate.substring(0, TITLE_MAX_LENGTH) : candidate;
        }
        return new SessionMetadata(sessionId, channelId, userId, nextTitle, mode, workMode, model, projectId,
                projectDir, status, messageCount + 1, createdAt, now.toString(), messageAt, userAt, isProcessing,
                isPinned, pinOrder, cronId, teamName, teamTemplateId, permissionSelection, runtimeStateRevision,
                sessionEquipment);
    }

    /**
     * Copy with a normalized title. An empty title clears it.
     *
     * @param value new title
     * @return the copy
     */
    public SessionMetadata withTitle(String value) {
        Instant now = Instant.now();
        String normalized = value == null ? "" : value.strip();
        if (normalized.length() > RENAME_MAX_LENGTH) {
            normalized = normalized.substring(0, RENAME_MAX_LENGTH);
        }
        return new SessionMetadata(sessionId, channelId, userId, normalized, mode, workMode, model, projectId,
                projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt, lastUserMessageAt,
                isProcessing, isPinned, pinOrder, cronId, teamName, teamTemplateId, permissionSelection,
                runtimeStateRevision, sessionEquipment);
    }

    /**
     * Copy with another model binding.
     *
     * @param nextModel model name, empty to unbind
     * @return the copy
     */
    public SessionMetadata withModel(String nextModel) {
        Instant now = Instant.now();
        String normalized = nextModel == null ? "" : nextModel.strip();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, normalized, projectId,
                projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt, lastUserMessageAt,
                isProcessing, isPinned, pinOrder, cronId, teamName, teamTemplateId, permissionSelection,
                runtimeStateRevision, sessionEquipment);
    }

    /**
     * Copy with another permission selection and a refreshed update time.
     *
     * @param value the new selection, or {@code null} to remove it
     * @return the copy
     * @since 2026-12-21
     */
    public SessionMetadata withPermissionSelection(PermissionSelection value) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model, projectId,
                projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt, lastUserMessageAt,
                isProcessing, isPinned, pinOrder, cronId, teamName, teamTemplateId, value, runtimeStateRevision,
                sessionEquipment);
    }

    /**
     * Copy with another equipment and a refreshed update time.
     *
     * @param value the new equipment, or {@code null} to remove it
     * @return the copy
     * @since 2026-12-23
     */
    public SessionMetadata withSessionEquipment(SessionEquipment value) {
        Instant now = Instant.now();
        return new SessionMetadata(sessionId, channelId, userId, title, mode, workMode, model, projectId,
                projectDir, status, messageCount, createdAt, now.toString(), lastMessageAt, lastUserMessageAt,
                isProcessing, isPinned, pinOrder, cronId, teamName, teamTemplateId, permissionSelection,
                runtimeStateRevision, value);
    }

    /**
     * Converts to the public JSON shape shared with Python 0.2.5.
     *
     * @return a mutable map ready for serialization
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", SCHEMA_VERSION);
        out.put("session_id", sessionId);
        out.put("channel_id", channelId);
        out.put("user_id", userId);
        out.put("title", title == null ? "" : title);
        out.put("display_title", title == null || title.isBlank() ? null : title);
        out.put("mode", mode);
        out.put("work_mode", workMode);
        out.put("model", model);
        out.put("project_id", projectId);
        out.put("project_dir", projectDir);
        out.put("status", status);
        out.put("message_count", messageCount);
        out.put("created_at", epochSeconds(createdAt));
        out.put("updated_at", epochSeconds(updatedAt));
        out.put("last_message_at", lastMessageAt);
        out.put("last_user_message_at", lastUserMessageAt);
        out.put("is_processing", isProcessing);
        out.put("is_active", isProcessing || "active".equals(status));
        out.put("pinned", isPinned);
        out.put("pin_order", pinOrder);
        out.put("cron_id", cronId);
        out.put("team_name", teamName);
        out.put("team_template_id", teamTemplateId);
        if (permissionSelection != null) {
            out.put(PermissionSelection.KEY, permissionSelection.toMap());
        }
        if (runtimeStateRevision > 0) {
            out.put(KEY_RUNTIME_STATE_REVISION, runtimeStateRevision);
        }
        if (sessionEquipment != null) {
            out.put(SessionEquipment.KEY, sessionEquipment.toMap());
        }
        return out;
    }

    /**
     * Parses metadata written by this implementation or by Python 0.2.5.
     *
     * @param value the persisted map
     * @return the metadata
     */
    public static SessionMetadata fromMap(Map<String, Object> value) {
        String created = string(value.get("created_at"));
        String updated = string(value.get("updated_at"));
        if (created.isEmpty()) {
            created = Instant.now().toString();
        }
        if (updated.isEmpty()) {
            updated = created;
        }
        double updatedEpoch = number(value.get("last_message_at"), instantEpoch(updated));
        return new SessionMetadata(string(value.get("session_id")), defaultString(value.get("channel_id"), "web"),
                string(value.get("user_id")), string(value.get("title")),
                defaultString(value.get("mode"), "agent"), defaultString(value.get("work_mode"), "work"),
                string(value.get("model")), defaultString(value.get("project_id"), "default"),
                string(value.get("project_dir")), defaultString(value.get("status"), "active"),
                integer(value.get("message_count"), 0), created, updated, updatedEpoch,
                number(value.get("last_user_message_at"), updatedEpoch), bool(value.get("is_processing")),
                bool(value.get("pinned")), integer(value.get("pin_order"), 0), string(value.get("cron_id")),
                string(value.get("team_name")), string(value.get("team_template_id")),
                PermissionSelection.fromMap(value.get(PermissionSelection.KEY)),
                Math.max(0L, integer(value.get(KEY_RUNTIME_STATE_REVISION), 0)),
                SessionEquipment.fromMap(value.get(SessionEquipment.KEY)));
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String defaultString(Object value, String fallback) {
        String normalized = string(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(string(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(string(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean isParsed ? isParsed : Boolean.parseBoolean(string(value));
    }

    private static double epochSeconds(String value) {
        if (value == null || value.isBlank()) {
            return 0D;
        }
        String text = value.strip();
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ignored) {
            // ISO 8601 timestamps from older Java metadata files.
        }
        try {
            return Instant.parse(text).toEpochMilli() / 1000.0D;
        } catch (RuntimeException ignored) {
            return 0D;
        }
    }

    private static double instantEpoch(String value) {
        try {
            return Instant.parse(value).toEpochMilli() / 1000.0D;
        } catch (RuntimeException ignored) {
            return Instant.now().toEpochMilli() / 1000.0D;
        }
    }
}
