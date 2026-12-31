/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.session.ProjectCreateResult;
import com.openjiuwen.service.server.session.ProjectMetadata;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.ProjectStoreException;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionPage;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.server.session.WorkMode;

import java.nio.file.Files;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Implements the nine project RPCs of phase one on top of the project registry and the session store.
 *
 * <p>They arrive in both editions (design section 1.6, fact 19). The registry {@code projects.json} is shared
 * with the Python kernel, but it never holds the two virtual default projects: this handler generates one on
 * demand for a work mode, anchored at {@code <agent root>/workspace/<work mode>}, and marks it with an
 * {@code is_default} field no stored entry carries. Visibility rules live here, not in the registry: the
 * registry persists, the handler decides what a request may see.
 *
 * <p>Write operations delegate to the registry, which validates identifiers and names, refuses default
 * projects and serializes concurrent access. Failures of the registry carry the stable Web RPC code and are
 * answered unchanged.
 *
 * @since 2026-12-21
 */
public final class ProjectRequestHandler {
    /** Git snapshot answered for every project: {@code project.git.*} is out of scope in phase one. */
    private static final Map<String, Object> DISABLED_GIT = Map.of("enabled", false, "status", "disabled");

    /** Answered when a mutation targets a virtual project. */
    private static final String CODE_FORBIDDEN = E2AConstants.CODE_FORBIDDEN;

    private static final String DEFAULT_PROJECT_NAME = "\u9ed8\u8ba4\u9879\u76ee";
    private static final int GET_SESSIONS_PAGE_SIZE = 50;

    private final ProjectStore projects;
    private final SessionStore sessions;
    private final Path agentRoot;

    /**
     * Creates the handler.
     *
     * @param projects project registry shared with the Python kernel
     * @param sessions session storage, source of the session lists and usage stamps
     * @param agentRoot the agent root directory; the default project of a work mode anchors at
     *                  {@code <agentRoot>/workspace/<work mode>}
     */
    public ProjectRequestHandler(ProjectStore projects, SessionStore sessions, Path agentRoot) {
        this.projects = projects;
        this.sessions = sessions;
        this.agentRoot = agentRoot.toAbsolutePath().normalize();
    }

    /**
     * {@code project.list}: visible projects of a work mode plus the virtual default project, ordered the way
     * the settings page shows them: pinned first by pin order, unpinned by recent use, the default last.
     *
     * @param request carrying an optional {@code work_mode} and {@code filter}
     * @return {@code projects}
     */
    public HandlerResult listProjects(E2ARequestContext request) {
        String workMode = optionalText(request.params().get("work_mode"));
        if (!workMode.isEmpty() && !WorkMode.SUPPORTED_WORK_MODES.contains(workMode)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "work_mode must be work or code");
        }
        String filter = optionalText(request.params().get("filter"));
        if (filter.isEmpty()) {
            filter = "all";
        }
        if (!List.of("all", "pinned", "unpinned").contains(filter)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "filter must be all, pinned or unpinned");
        }
        List<ProjectMetadata> stored = new ArrayList<>();
        for (ProjectMetadata project : projects.list(false)) {
            if (!workMode.isEmpty() && !project.workMode().equals(workMode)) {
                continue;
            }
            if ("pinned".equals(filter) && !project.isPinned()) {
                continue;
            }
            if ("unpinned".equals(filter) && project.isPinned()) {
                continue;
            }
            stored.add(project);
        }
        Map<String, Double> usage = lastUseByProject();
        // Pinned first by pin order, then unpinned by recent use, exactly as the page shows them.
        stored.sort(Comparator.comparing(ProjectMetadata::isPinned).reversed()
                .thenComparingInt(ProjectMetadata::pinOrder)
                .thenComparing(project -> usage.getOrDefault(project.projectId(), 0.0D),
                        Comparator.reverseOrder())
                .thenComparing(ProjectMetadata::projectId));
        List<Map<String, Object>> entries = new ArrayList<>();
        for (ProjectMetadata project : stored) {
            entries.add(listEntry(project, usage.getOrDefault(project.projectId(), 0.0D)));
        }
        List<String> defaultModes = workMode.isEmpty() ? List.of(WorkMode.DEFAULT_WEB_WORK_MODE,
                WorkMode.DEFAULT_TUI_WORK_MODE) : List.of(workMode);
        for (String mode : defaultModes) {
            if ("pinned".equals(filter)) {
                continue;
            }
            ProjectMetadata defaultProject = defaultProject(mode);
            entries.add(listEntry(defaultProject, usage.getOrDefault(defaultProject.projectId(), 0.0D)));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projects", entries);
        return HandlerResult.ok(result);
    }

    /**
     * {@code project.info}: one project, flattened. The default projects are generated, never looked up.
     *
     * @param request carrying {@code project_id}
     * @return the project object and its fields again at the top level
     */
    public HandlerResult getProject(E2ARequestContext request) {
        String projectId = text(request.params().get("project_id"));
        if (projectId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "project_id is required");
        }
        ProjectMetadata project;
        if (WorkMode.isDefaultProjectId(projectId)) {
            project = defaultProjectOfWorkMode(projectId);
        } else {
            Optional<ProjectMetadata> stored = projects.get(projectId);
            if (stored.isEmpty() || stored.get().isHidden()) {
                return notFound(projectId);
            }
            project = stored.get();
        }
        Map<String, Object> payload = new LinkedHashMap<>(project.toMap());
        payload.put("project", project.toMap());
        return HandlerResult.ok(payload);
    }

    /**
     * {@code project.get_sessions}: the visible sessions of one project, newest user message first, paged.
     *
     * @param request carrying {@code project_id}, optional {@code limit} and {@code offset}
     * @return {@code sessions} and {@code total}
     */
    public HandlerResult listProjectSessions(E2ARequestContext request) {
        String projectId = text(request.params().get("project_id"));
        if (projectId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "project_id is required");
        }
        int limit = nonNegative(request.params().get("limit"), GET_SESSIONS_PAGE_SIZE);
        int offset = nonNegative(request.params().get("offset"), 0);
        if (limit < 0 || offset < 0) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "limit and offset must be non-negative");
        }
        boolean isDefault = WorkMode.isDefaultProjectId(projectId);
        if (!isDefault) {
            Optional<ProjectMetadata> stored = projects.get(projectId);
            if (stored.isEmpty() || stored.get().isHidden()) {
                return notFound(projectId);
            }
        }
        List<SessionMetadata> attributed = new ArrayList<>();
        for (SessionMetadata session : allSessions()) {
            // Ordinary project sessions exclude pinned, cron execution sessions, and non-web channels,
            // matching Python load_project_sessions.
            if (session.isPinned() || !text(session.cronId()).isEmpty()
                    || !"web".equals(session.channelId())) {
                continue;
            }
            if (belongsTo(session, projectId, isDefault)) {
                attributed.add(session);
            }
        }
        attributed.sort(Comparator.comparingDouble(SessionMetadata::lastUserMessageAt).reversed()
                .thenComparing(SessionMetadata::sessionId, Comparator.reverseOrder()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SessionMetadata session : attributed.subList(Math.min(offset, attributed.size()),
                Math.min(attributed.size(), offset + limit))) {
            rows.add(sessionInfo(session, session.cronId()));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", rows);
        result.put("total", attributed.size());
        return HandlerResult.ok(result);
    }

    /**
     * {@code project.get_cron_sessions}: the cron execution sessions of one project, newest user message first,
     * paged. Mirrors Python {@code load_project_cron_sessions}: pinned sessions are skipped, an optional
     * {@code cron_id} filters the list, and legacy sessions whose id follows the {@code cron_*} naming
     * convention are matched when their metadata carries no {@code cron_id}.
     *
     * @param request carrying {@code project_id}, optional {@code cron_id}, {@code limit} and {@code offset}
     * @return {@code sessions} and {@code total}
     */
    public HandlerResult listProjectCronSessions(E2ARequestContext request) {
        String projectId = truthyProjectId(request.params().get("project_id"));
        if (projectId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "project_id is required");
        }
        if (!WorkMode.isDefaultProjectId(projectId) && isUnavailableProject(projectId)) {
            return cronSessionsProjectNotFound();
        }
        Set<String> visibleIds = new HashSet<>();
        Set<String> removedIds = new HashSet<>();
        for (ProjectMetadata project : projects.list(true)) {
            if (project.isHidden()) {
                removedIds.add(project.projectId());
            } else {
                visibleIds.add(project.projectId());
            }
        }
        String cronId = text(request.params().get("cron_id"));
        List<SessionMetadata> matched = new ArrayList<>();
        Set<String> repaired = new HashSet<>();
        for (SessionMetadata session : allSessions()) {
            if (!isCronSessionMatch(session, projectId, cronId, visibleIds, removedIds)) {
                continue;
            }
            if (isLegacyCronSessionMatched(session, cronId)) {
                repaired.add(session.sessionId());
            }
            matched.add(session);
        }
        Page page = parsePage(request.params());
        return cronSessionsResult(page, matched, repaired, cronId);
    }

    private boolean isUnavailableProject(String projectId) {
        try {
            Optional<ProjectMetadata> stored = projects.get(projectId);
            return stored.isEmpty() || stored.get().isHidden();
        } catch (ProjectStoreException | IllegalArgumentException undefined) {
            return true;
        }
    }

    private static boolean isCronSessionMatch(SessionMetadata session, String projectId, String cronId,
            Set<String> visibleIds, Set<String> removedIds) {
        if (session.isPinned()) {
            return false;
        }
        String storedCronId = text(session.cronId());
        String sessionId = session.sessionId() == null ? "" : session.sessionId();
        boolean isNameMatched = !cronId.isEmpty() && storedCronId.isEmpty()
                && cronSessionMatchesJob(sessionId, cronId);
        if (isNameMatched) {
            // Only sessions without a bound project migrate to the queried project; an existing
            // binding must still match so another project's legacy session is not listed.
            return text(session.projectId()).isEmpty()
                    || cronSessionProjectMatches(session, projectId, visibleIds, removedIds, cronId);
        }
        if (storedCronId.isEmpty()) {
            return false;
        }
        if (!cronId.isEmpty() && !cronId.equals(storedCronId)) {
            return false;
        }
        return cronSessionProjectMatches(session, projectId, visibleIds, removedIds, cronId);
    }

    private static boolean isLegacyCronSessionMatched(SessionMetadata session, String cronId) {
        if (cronId.isEmpty() || !text(session.cronId()).isEmpty()) {
            return false;
        }
        String sessionId = session.sessionId() == null ? "" : session.sessionId();
        return cronSessionMatchesJob(sessionId, cronId);
    }

    private static HandlerResult cronSessionsResult(Page page, List<SessionMetadata> matched,
            Set<String> repaired, String cronId) {
        matched.sort(Comparator.comparingDouble(SessionMetadata::lastUserMessageAt).reversed()
                .thenComparing(SessionMetadata::sessionId, Comparator.reverseOrder()));
        int from = Math.min(page.offset(), matched.size());
        int to = page.limit() == null ? matched.size() : Math.min(matched.size(), from + page.limit());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SessionMetadata session : matched.subList(from, to)) {
            String effectiveCronId = repaired.contains(session.sessionId()) ? cronId : session.cronId();
            rows.add(sessionInfo(session, effectiveCronId));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", rows);
        result.put("total", matched.size());
        return HandlerResult.ok(result);
    }

    /**
     * Projects session metadata to the Python {@code SessionInfo} wire shape (23 keys).
     *
     * @param session stored session metadata
     * @param cronId cron id to expose, overriding the stored value when backfilled
     * @return projected session info map
     */
    private static Map<String, Object> sessionInfo(SessionMetadata session, String cronId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session_id", session.sessionId() == null ? "" : session.sessionId());
        out.put("title", session.title() == null ? "" : session.title());
        out.put("created_at", epochSeconds(session.createdAt()));
        out.put("last_message_at", session.lastMessageAt());
        out.put("message_count", session.messageCount());
        out.put("mode", session.mode() == null ? "unknown" : session.mode());
        out.put("type", "chat");
        out.put("team_name", session.teamName() == null ? "" : session.teamName());
        out.put("agent_group_name", "");
        out.put("pinned", session.isPinned());
        out.put("pin_order", session.pinOrder());
        out.put("project_dir", session.projectDir() == null ? "" : session.projectDir());
        out.put("project_id", session.projectId() == null ? "" : session.projectId());
        out.put("cron_id", cronId == null ? "" : cronId);
        out.put("last_user_message_at", session.lastUserMessageAt());
        out.put("model", session.model() == null ? "" : session.model());
        out.put("model_selection", null);
        out.put("moa_enabled", false);
        out.put("work_mode", session.workMode() == null || session.workMode().isBlank()
                ? WorkMode.DEFAULT_WEB_WORK_MODE : session.workMode());
        out.put("history_path", "");
        out.put("lifecycle_operation", null);
        out.put("execution_blocked", false);
        out.put("stop_pending", false);
        return out;
    }

    /**
     * Python truthiness for the required {@code project_id}: zero, empty containers and false are empty.
     *
     * @param raw the raw request value
     * @return the truthy project identifier, empty when absent
     */
    private static String truthyProjectId(Object raw) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof Boolean isFlag) {
            return isFlag ? "true" : "";
        }
        if (raw instanceof Number number) {
            return number.doubleValue() == 0D ? "" : String.valueOf(raw).strip();
        }
        if (raw instanceof java.util.Collection<?> collection && collection.isEmpty()) {
            return "";
        }
        if (raw instanceof Map<?, ?> map && map.isEmpty()) {
            return "";
        }
        return text(raw);
    }

    /**
     * Python {@code project.get_cron_sessions} reports a bare lowercase not-found message.
     *
     * @return the not-found answer
     */
    private static HandlerResult cronSessionsProjectNotFound() {
        return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND, "project not found");
    }

    /**
     * Converts a stored ISO timestamp to the numeric epoch seconds Python exposes as {@code created_at}.
     *
     * @param raw stored timestamp text
     * @return epoch seconds, or 0 when absent or unparseable
     */
    private static double epochSeconds(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0D;
        }
        String value = raw.trim();
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException ignored) {
            // Stored timestamps are ISO-8601 instants; fall through to parse them.
        }
        try {
            return Instant.parse(value).toEpochMilli() / 1000.0D;
        } catch (DateTimeParseException ignored) {
            return 0D;
        }
    }

    /** One page request: {@code limit} is {@code null} when the caller did not name one. */
    private record Page(Integer limit, int offset) {
    }

    /**
     * Permissive pagination parsing, matching Python {@code _parse_page}.
     *
     * @param params the request parameters
     * @return the parsed page
     */
    private static Page parsePage(Map<String, Object> params) {
        Integer limit = parsePageInt(params.get("limit"));
        Integer offset = parsePageInt(params.get("offset"));
        return new Page(limit == null ? null : Math.max(1, limit), offset == null ? 0 : Math.max(0, offset));
    }

    private static Integer parsePageInt(Object raw) {
        Integer result = null;
        if (raw instanceof Number number) {
            result = parsePageNumber(number);
        }
        if (raw instanceof String text) {
            result = parsePageText(text);
        }
        return result;
    }

    private static Integer parsePageNumber(Number number) {
        Integer result = null;
        if (number instanceof Double || number instanceof Float) {
            double value = number.doubleValue();
            if (Double.isFinite(value) && value == Math.rint(value)) {
                result = clampPageInt(value);
            }
        } else {
            result = clampPageInt(number.doubleValue());
        }
        return result;
    }

    private static Integer parsePageText(String text) {
        String stripped = text.strip();
        Integer result = null;
        if (!stripped.isEmpty() && stripped.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
            try {
                result = Integer.parseInt(stripped);
            } catch (NumberFormatException tooLarge) {
                result = Integer.MAX_VALUE;
            }
        }
        return result;
    }

    private static Integer clampPageInt(double value) {
        if (value >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (value <= Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        return (int) value;
    }

    private static boolean cronSessionMatchesJob(String sessionId, String cronId) {
        return sessionId.equals("cron_" + cronId)
                || (sessionId.startsWith("cron_") && sessionId.endsWith("_" + cronId));
    }

    private static boolean cronSessionProjectMatches(SessionMetadata session, String projectId,
            Set<String> visibleIds, Set<String> removedIds, String cronId) {
        String actual = attributedProject(session, visibleIds, removedIds);
        if (actual.equals(projectId)) {
            return true;
        }
        // A job without a project keeps "" and runs as default/default_code; both virtual defaults are one
        // bucket when the job identity is known, matching Python cron_session_project_matches.
        return !cronId.isEmpty() && WorkMode.isDefaultProjectId(projectId)
                && (WorkMode.DEFAULT_PROJECT_ID_WORK.equals(actual)
                        || WorkMode.DEFAULT_PROJECT_ID_CODE.equals(actual));
    }

    private static String attributedProject(SessionMetadata session, Set<String> visibleIds,
            Set<String> removedIds) {
        String bound = text(session.projectId());
        if (!bound.isEmpty()) {
            if (visibleIds.contains(bound)) {
                return bound;
            }
            if (removedIds.contains(bound)) {
                return "";
            }
        }
        return WorkMode.DEFAULT_TUI_WORK_MODE.equals(session.workMode())
                ? WorkMode.DEFAULT_PROJECT_ID_CODE : WorkMode.DEFAULT_PROJECT_ID_WORK;
    }

    /**
     * {@code project.pinned_sessions}: always empty, because {@code session.pin} is out of scope in phase one.
     *
     * @param request the request, which carries no business parameters
     * @return {@code sessions}
     */
    public HandlerResult listPinnedSessions(E2ARequestContext request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", List.of());
        return HandlerResult.ok(result);
    }

    /**
     * {@code project.create}: validates the request, then delegates to the registry, which creates the
     * project or restores a hidden one at the same directory.
     *
     * @param request carrying {@code name}, optional {@code project_dir}, {@code work_mode},
     *                {@code additional_dirs}
     * @return the identifiers of the new project and the project itself
     */
    public HandlerResult createProject(E2ARequestContext request) {
        String name = text(request.params().get("name"));
        if (name.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "name is required");
        }
        String workMode = optionalText(request.params().get("work_mode"));
        if (workMode.isEmpty()) {
            workMode = WorkMode.DEFAULT_WEB_WORK_MODE;
        }
        if (!WorkMode.SUPPORTED_WORK_MODES.contains(workMode)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "work_mode must be work or code");
        }
        String projectDir = text(request.params().get("project_dir"));
        if (!projectDir.isEmpty() && !Path.of(projectDir).isAbsolute()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "project_dir must be an absolute path");
        }
        HandlerResult rejected = validateAdditionalDirs(request.params().get("additional_dirs"));
        if (rejected != null) {
            return rejected;
        }
        ProjectCreateResult created;
        try {
            created = projects.createOrRestore(name, projectDir, workMode);
        } catch (ProjectStoreException failure) {
            return HandlerResult.fail(failure.code(), failure.getMessage());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("project_id", created.project().projectId());
        payload.put("project_dir", created.project().projectDir());
        payload.put("restored", created.isRestored());
        payload.put("work_mode", created.project().workMode());
        payload.put("git", DISABLED_GIT);
        payload.put("project", created.project().toMap());
        return HandlerResult.ok(payload);
    }

    /**
     * {@code project.rename}: renames a stored project; the default projects cannot be renamed.
     *
     * @param request carrying {@code project_id} and {@code name}
     * @return the updated project
     */
    public HandlerResult renameProject(E2ARequestContext request) {
        String name = text(request.params().get("name"));
        if (name.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "name is required");
        }
        return mutate(request.params().get("project_id"), project -> projects.rename(project, name));
    }

    /**
     * {@code project.pin}: pins or unpins a stored project; the default projects cannot be pinned.
     *
     * @param request carrying {@code project_id} and {@code pinned}
     * @return the updated project
     */
    public HandlerResult pinProject(E2ARequestContext request) {
        Object raw = request.params().get("pinned");
        if (!(raw instanceof Boolean isPinned)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "pinned must be a boolean");
        }
        return mutate(request.params().get("project_id"), project -> projects.pin(project, isPinned));
    }

    /**
     * {@code project.remove}: soft-deletes a stored project. Sessions keep their files but disappear from
     * every project list until the project is restored.
     *
     * @param request carrying {@code project_id}
     * @return identifiers of the removal and the number of affected sessions
     */
    public HandlerResult removeProject(E2ARequestContext request) {
        String projectId = text(request.params().get("project_id"));
        if (projectId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "project_id is required");
        }
        if (WorkMode.isDefaultProjectId(projectId)) {
            return forbidden(projectId, "removed");
        }
        Optional<ProjectMetadata> existing = projects.get(projectId);
        if (existing.isEmpty() || existing.get().isHidden()) {
            return notFound(projectId);
        }
        Optional<ProjectMetadata> hidden;
        try {
            hidden = projects.hide(projectId);
        } catch (ProjectStoreException failure) {
            return HandlerResult.fail(failure.code(), failure.getMessage());
        }
        if (hidden.isEmpty()) {
            return notFound(projectId);
        }
        long affected = allSessions().stream().filter(session -> belongsTo(session, projectId, false)).count();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("project_id", projectId);
        payload.put("hidden", true);
        payload.put("affected_sessions", affected);
        return HandlerResult.ok(payload);
    }

    /**
     * {@code project.restore}: brings a soft-deleted project back; a visible project is a conflict.
     *
     * @param request carrying {@code project_id}
     * @return the restored project
     */
    public HandlerResult restoreProject(E2ARequestContext request) {
        return mutate(request.params().get("project_id"), project -> projects.restore(project));
    }

    /**
     * Runs one registry write after the common validation: the identifier must be present, the default
     * projects refuse every write, and a registry failure keeps its stable code.
     *
     * @param rawProjectId the raw {@code project_id} parameter
     * @param operation the registry operation
     * @return the outcome
     */
    private HandlerResult mutate(Object rawProjectId, java.util.function.Function<String,
            Optional<ProjectMetadata>> operation) {
        String projectId = text(rawProjectId);
        if (projectId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "project_id is required");
        }
        if (WorkMode.isDefaultProjectId(projectId)) {
            return forbidden(projectId, "modified");
        }
        Optional<ProjectMetadata> updated;
        try {
            updated = operation.apply(projectId);
        } catch (ProjectStoreException failure) {
            return HandlerResult.fail(failure.code(), failure.getMessage());
        }
        if (updated.isEmpty()) {
            return notFound(projectId);
        }
        Map<String, Object> payload = new LinkedHashMap<>(updated.get().toMap());
        payload.put("project", updated.get().toMap());
        return HandlerResult.ok(payload);
    }

    /**
     * Generates the virtual default project of a work mode. It is never stored.
     *
     * @param workMode the work mode whose default project is generated
     * @return the virtual default project of the work mode
     */
    private ProjectMetadata defaultProject(String workMode) {
        String projectId = WorkMode.resolveDefaultProjectId(workMode);
        Path directory = agentRoot.resolve("workspace").resolve(workMode);
        Map<String, Object> extras = new LinkedHashMap<>();
        extras.put("is_default", true);
        return new ProjectMetadata(projectId, DEFAULT_PROJECT_NAME, directory.toString(), false, 0, false,
                0.0D, 0.0D, workMode, DISABLED_GIT, extras);
    }

    /**
     * The default project for a given identifier, which must be one of the two defaults.
     *
     * @param projectId the identifier of the default project
     * @return the default project of the identifier
     */
    private ProjectMetadata defaultProjectOfWorkMode(String projectId) {
        return defaultProject(WorkMode.DEFAULT_PROJECT_ID_CODE.equals(projectId)
                ? WorkMode.DEFAULT_TUI_WORK_MODE : WorkMode.DEFAULT_WEB_WORK_MODE);
    }

    /**
     * One entry of the {@code project.list} answer.
     *
     * @param project the project the entry describes
     * @param lastUse the stamp of the newest user message of the project's sessions
     * @return one entry of the {@code project.list} answer
     */
    private static Map<String, Object> listEntry(ProjectMetadata project, double lastUse) {
        Map<String, Object> entry = new LinkedHashMap<>(project.toMap());
        entry.put("last_user_message_at", lastUse);
        return entry;
    }

    /**
     * The newest user message of each project's sessions, the stamp the list orders unpinned projects by.
     * A session written before the project binding existed carries the identifier {@code default}; the
     * default project of its work mode claims it.
     *
     * @return the newest user message of each project's sessions, by project identifier
     */
    private Map<String, Double> lastUseByProject() {
        Map<String, Double> usage = new LinkedHashMap<>();
        for (SessionMetadata session : allSessions()) {
            String projectId = session.projectId() == null || session.projectId().isEmpty()
                    ? WorkMode.resolveDefaultProjectId(session.workMode()) : session.projectId();
            usage.merge(projectId, session.lastUserMessageAt(), Math::max);
        }
        return usage;
    }

    /**
     * Whether a session is attributed to a project, following the binding rules of design section 5.13.
     *
     * @param session the session that is attributed
     * @param projectId the identifier of the project
     * @param isDefault whether the project is the virtual default project
     * @return whether the session is attributed to the project
     */
    private static boolean belongsTo(SessionMetadata session, String projectId, boolean isDefault) {
        return belongsToStatic(session, projectId) || (isDefault
                && WorkMode.resolveDefaultProjectId(session.workMode()).equals(projectId)
                && WorkMode.isDefaultProjectId(session.projectId()));
    }

    private static boolean belongsToStatic(SessionMetadata session, String projectId) {
        return session.projectId() != null && session.projectId().equals(projectId);
    }

    /**
     * All visible sessions, paged through the store at full page size.
     *
     * @return all visible sessions
     */
    private List<SessionMetadata> allSessions() {
        List<SessionMetadata> all = new ArrayList<>();
        int offset = 0;
        SessionPage page;
        do {
            page = sessions.list(200, offset);
            all.addAll(page.sessions());
            offset += page.sessions().size();
        } while (offset < page.total() && !page.sessions().isEmpty());
        return all;
    }

    /**
     * Every absolute existing directory inside {@code additional_dirs} is accepted; anything else is not.
     *
     * @param raw the submitted {@code additional_dirs} value
     * @return the answer of the call
     */
    private HandlerResult validateAdditionalDirs(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof List<?> dirs)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "additional_dirs must be an array");
        }
        for (Object item : dirs) {
            String dir = text(item);
            if (dir.isEmpty() || !Path.of(dir).isAbsolute() || !Files.isDirectory(Path.of(dir),
                    LinkOption.NOFOLLOW_LINKS)) {
                return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                        "additional_dirs must name existing absolute directories: " + dir);
            }
        }
        return null;
    }

    private static HandlerResult notFound(String projectId) {
        return HandlerResult.fail(E2AConstants.CODE_NOT_FOUND, "Project not found: " + projectId);
    }

    private static HandlerResult forbidden(String projectId, String action) {
        return HandlerResult.fail(CODE_FORBIDDEN,
                "The default project cannot be " + action + ": " + projectId);
    }

    private static int nonNegative(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.intValue() < 0 ? -1 : number.intValue();
        }
        try {
            int parsed = Integer.parseInt(String.valueOf(value).strip());
            return parsed < 0 ? -1 : parsed;
        } catch (NumberFormatException notANumber) {
            return -1;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String optionalText(Object value) {
        return text(value).toLowerCase(Locale.ROOT);
    }
}
