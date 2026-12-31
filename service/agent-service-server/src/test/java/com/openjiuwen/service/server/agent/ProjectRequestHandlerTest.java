/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.ProjectMetadata;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionCreateRequest;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.server.session.WorkMode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Covers the nine project RPCs (requirement R9): the virtual default project, the ordering and filtering of
 * the list, the validation of {@code project.create}, the refusal of the default projects, and the lifecycle
 * of a removal and its undo.
 *
 * <p>The registry and the session store are the real file based implementations over a temporary directory,
 * so the tests exercise the same persistence the runtime uses.
 *
 * @since 2026-12-21
 */
class ProjectRequestHandlerTest {
    private static final String E2A_BAD_REQUEST = "BAD_REQUEST";
    private static final String E2A_NOT_FOUND = "NOT_FOUND";
    private static final String FORBIDDEN = "FORBIDDEN";

    @TempDir
    Path home;

    private ProjectStore projects;
    private SessionStore sessions;
    private ProjectRequestHandler handler;

    @BeforeEach
    void setUp() throws IOException {
        projects = new FileProjectStore(home.resolve("profile").resolve("agent").resolve("projects.json"),
                home.resolve("workspace"));
        sessions = new FileSessionStore(home.resolve("agent").resolve("sessions-java"));
        handler = new ProjectRequestHandler(projects, sessions, home);
        Files.createDirectories(home.resolve("workspace"));
    }

    @Test
    void defaultProjectIsGeneratedAndNeverStored() {
        HandlerResult result = handler.getProject(request("project.info", "project_id", "default"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("project_id")).isEqualTo("default");
        assertThat(result.getResult().get("is_default")).isEqualTo(true);
        assertThat(result.getResult().get("project_dir"))
                .isEqualTo(home.resolve("workspace").resolve("work").toString());
        assertThat(projects.list(true)).isEmpty();
    }

    @Test
    void defaultProjectOfCodeModeAnchorsAtTheCodeWorkspace() {
        HandlerResult result = handler.getProject(request("project.info", "project_id", "default_code"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("project_dir"))
                .isEqualTo(home.resolve("workspace").resolve("code").toString());
    }

    @Test
    void listAppendsTheDefaultProjectsLastAndFiltersByWorkMode() {
        ProjectMetadata alpha = projects.createOrRestore("alpha", "", "work").project();
        projects.createOrRestore("beta", "", "code");

        HandlerResult all = handler.listProjects(request("project.list"));
        assertThat(all.isSuccess()).isTrue();
        List<Map<String, Object>> entries = projectList(all);
        // Both stored projects come first, the two virtual defaults last.
        assertThat(ids(entries)).hasSize(4);
        assertThat(ids(entries)).endsWith("default", "default_code");
        assertThat(ids(entries)).contains(alpha.projectId());

        HandlerResult workOnly = handler.listProjects(request("project.list", "work_mode", "work"));
        List<Map<String, Object>> workEntries = projectList(workOnly);
        assertThat(ids(workEntries)).containsExactly(alpha.projectId(), "default");
    }

    @Test
    void listOrdersUnpinnedProjectsByTheirLastUse() throws IOException {
        ProjectMetadata older = projects.createOrRestore("alpha", "", "work").project();
        ProjectMetadata newer = projects.createOrRestore("beta", "", "work").project();
        sessionIn(older, "s-old", 100.0D);
        sessionIn(newer, "s-new", 200.0D);

        HandlerResult result = handler.listProjects(request("project.list"));
        List<Map<String, Object>> entries = projectList(result);

        // The default projects sit at the end; the unpinned stores come before them, newest use first.
        assertThat(ids(entries)).startsWith(newer.projectId(), older.projectId())
                .endsWith("default", "default_code");
    }

    @Test
    void listRejectsAnUnknownWorkModeAndFilter() {
        HandlerResult mode = handler.listProjects(request("project.list", "work_mode", "team"));
        HandlerResult filter = handler.listProjects(request("project.list", "filter", "hidden"));

        assertThat(mode.getCode()).isEqualTo(E2A_BAD_REQUEST);
        assertThat(filter.getCode()).isEqualTo(E2A_BAD_REQUEST);
    }

    @Test
    void getSessionsOfTheDefaultProjectIncludesUnboundSessionsOfItsMode() throws IOException {
        ProjectMetadata stored = projects.createOrRestore("alpha", "", "work").project();
        sessionIn(stored, "s-stored", 100.0D);
        SessionCreateRequest unbound = new SessionCreateRequest("t1", "web", "u1", "", "agent", "work", "", "", "");
        String unboundId = sessions.create(unbound).metadata().sessionId();
        sessions.appendHistory(unboundId, HistoryRecord.user("r1", "web", "hello", 300.0D));

        HandlerResult result = handler.listProjectSessions(request("project.get_sessions",
                "project_id", "default"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("total")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> listed = (List<Map<String, Object>>) result.getResult().get("sessions");
        assertThat(listed.get(0).get("session_id")).isEqualTo(unboundId);
    }

    @Test
    void getSessionsPagesAndRejectsNegativePaging() throws IOException {
        ProjectMetadata stored = projects.createOrRestore("alpha", "", "work").project();
        String older = sessionIn(stored, "s-1", 100.0D);
        String newer = sessionIn(stored, "s-2", 200.0D);

        HandlerResult paged = handler.listProjectSessions(request("project.get_sessions",
                "project_id", stored.projectId(), "limit", 1, "offset", 1));
        assertThat(paged.getResult().get("total")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> listed = (List<Map<String, Object>>) paged.getResult().get("sessions");
        assertThat(listed).hasSize(1);
        // Newest first: offset 1 lands on the older session.
        assertThat(listed.get(0).get("session_id")).isEqualTo(older);

        HandlerResult negative = handler.listProjectSessions(request("project.get_sessions",
                "project_id", stored.projectId(), "offset", -1));
        assertThat(negative.getCode()).isEqualTo(E2A_BAD_REQUEST);
    }

    @Test
    void cronSessionsListNewestFirstAndFilterByJob() {
        ProjectMetadata project = projects.createOrRestore("alpha", "", "work").project();
        String ordinary = sessionIn(project, "ordinary", 50.0D);
        String older = cronSessionIn(project, "cron-old", "job-a", 100.0D);
        String newer = cronSessionIn(project, "cron-new", "job-a", 200.0D);
        String otherJob = cronSessionIn(project, "cron-other", "job-b", 300.0D);

        HandlerResult ordinaryList = handler.listProjectSessions(request("project.get_sessions",
                "project_id", project.projectId()));
        assertThat(ordinaryList.isSuccess()).isTrue();
        assertThat(sessionIds(ordinaryList)).containsExactly(ordinary);

        HandlerResult all = handler.listProjectCronSessions(request("project.get_cron_sessions",
                "project_id", project.projectId()));
        assertThat(all.isSuccess()).isTrue();
        assertThat(all.getResult().get("total")).isEqualTo(3);
        assertThat(sessionIds(all)).containsExactly(otherJob, newer, older);

        HandlerResult filtered = handler.listProjectCronSessions(request("project.get_cron_sessions",
                "project_id", project.projectId(), "cron_id", "job-a"));
        assertThat(filtered.getResult().get("total")).isEqualTo(2);
        assertThat(sessionIds(filtered)).containsExactly(newer, older);

        HandlerResult paged = handler.listProjectCronSessions(request("project.get_cron_sessions",
                "project_id", project.projectId(), "cron_id", "job-a", "limit", 1, "offset", 1));
        assertThat(paged.getResult().get("total")).isEqualTo(2);
        assertThat(sessionIds(paged)).containsExactly(older);
    }

    @Test
    void cronSessionsMergeVirtualDefaultsAndSkipHidden() {
        String codeDefault = cronSessionIn(WorkMode.DEFAULT_TUI_WORK_MODE, WorkMode.DEFAULT_PROJECT_ID_CODE,
                "code-default", "job-default", 100.0D);
        String workDefault = cronSessionIn(WorkMode.DEFAULT_WEB_WORK_MODE, WorkMode.DEFAULT_PROJECT_ID_WORK,
                "work-default", "job-default", 200.0D);
        ProjectMetadata hidden = projects.createOrRestore("hidden", "", "work").project();
        cronSessionIn(hidden, "hidden-run", "job-default", 300.0D);
        projects.hide(hidden.projectId());

        HandlerResult result = handler.listProjectCronSessions(request("project.get_cron_sessions",
                "project_id", "default", "cron_id", "job-default"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(sessionIds(result)).containsExactly(workDefault, codeDefault);
    }

    @Test
    void cronSessionsValidateRequiredAndUnknownProject() {
        HandlerResult missing = handler.listProjectCronSessions(request("project.get_cron_sessions"));
        HandlerResult malformed = handler.listProjectCronSessions(request("project.get_cron_sessions",
                "project_id", "missing"));
        HandlerResult unknown = handler.listProjectCronSessions(request("project.get_cron_sessions",
                "project_id", "0".repeat(32)));

        assertThat(missing.getCode()).isEqualTo(E2A_BAD_REQUEST);
        assertThat(malformed.getCode()).isEqualTo(E2A_NOT_FOUND);
        assertThat(unknown.getCode()).isEqualTo(E2A_NOT_FOUND);
    }

    @Test
    void createValidatesNameDirectoryAndAdditionalDirs() throws IOException {
        HandlerResult unnamed = handler.createProject(request("project.create"));
        HandlerResult relative = handler.createProject(request("project.create", "name", "demo",
                "project_dir", "relative/path"));
        HandlerResult additional = handler.createProject(request("project.create", "name", "demo",
                "additional_dirs", List.of("not-absolute")));

        assertThat(unnamed.getCode()).isEqualTo(E2A_BAD_REQUEST);
        assertThat(relative.getCode()).isEqualTo(E2A_BAD_REQUEST);
        assertThat(additional.getCode()).isEqualTo(E2A_BAD_REQUEST);
    }

    @Test
    void createAnswersMissingDirectoryWithProjectDirMissing() {
        Path missing = home.resolve("nowhere");
        HandlerResult result = handler.createProject(request("project.create", "name", "demo",
                "project_dir", missing.toString()));

        assertThat(result.getCode()).isEqualTo("PROJECT_DIR_MISSING");
    }

    @Test
    void createWithAnExplicitDirectoryRegistersAndAnswersTheSnapshot() throws IOException {
        Path directory = home.resolve("existing");
        Files.createDirectories(directory);
        HandlerResult result = handler.createProject(request("project.create", "name", "demo",
                "project_dir", directory.toString()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("restored")).isEqualTo(false);
        assertThat(String.valueOf(result.getResult().get("project_dir"))).endsWith("existing");
        assertThat(projects.list(false)).hasSize(1);
    }

    @Test
    void createRestoresAHiddenProjectAtTheSameDirectory() throws IOException {
        Path directory = home.resolve("again");
        Files.createDirectories(directory);
        handler.createProject(request("project.create", "name", "demo", "project_dir", directory.toString()));
        String projectId = projects.list(false).get(0).projectId();
        projects.hide(projectId);

        HandlerResult result = handler.createProject(request("project.create", "name", "demo-2",
                "project_dir", directory.toString()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("restored")).isEqualTo(true);
        assertThat(result.getResult().get("project_id")).isEqualTo(projectId);
    }

    @Test
    void defaultProjectsRefuseRenamePinAndRemove() {
        HandlerResult rename = handler.renameProject(request("project.rename", "project_id", "default",
                "name", "mine"));
        HandlerResult pin = handler.pinProject(request("project.pin", "project_id", "default_code",
                "pinned", true));
        HandlerResult remove = handler.removeProject(request("project.remove", "project_id", "default"));

        assertThat(rename.getCode()).isEqualTo(FORBIDDEN);
        assertThat(pin.getCode()).isEqualTo(FORBIDDEN);
        assertThat(remove.getCode()).isEqualTo(FORBIDDEN);
    }

    @Test
    void pinRequiresABooleanAndStoresThePinOrder() {
        ProjectMetadata stored = projects.createOrRestore("alpha", "", "work").project();

        HandlerResult invalid = handler.pinProject(request("project.pin", "project_id", stored.projectId(),
                "pinned", "yes"));
        HandlerResult pinned = handler.pinProject(request("project.pin", "project_id", stored.projectId(),
                "pinned", true));

        assertThat(invalid.getCode()).isEqualTo(E2A_BAD_REQUEST);
        assertThat(pinned.isSuccess()).isTrue();
        assertThat(projects.get(stored.projectId()).orElseThrow().isPinned()).isTrue();
    }

    @Test
    void removeHidesTheProjectAndReportsTheAffectedSessions() throws IOException {
        ProjectMetadata stored = projects.createOrRestore("alpha", "", "work").project();
        sessionIn(stored, "s-1", 100.0D);
        sessionIn(stored, "s-2", 200.0D);

        HandlerResult result = handler.removeProject(request("project.remove", "project_id",
                stored.projectId()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("project_id")).isEqualTo(stored.projectId());
        assertThat(result.getResult().get("hidden")).isEqualTo(true);
        assertThat(result.getResult().get("affected_sessions")).isEqualTo(2L);
        assertThat(projects.get(stored.projectId()).orElseThrow().isHidden()).isTrue();
    }

    @Test
    void removedProjectVanishesFromListInfoAndSessionsUntilRestored() throws IOException {
        ProjectMetadata stored = projects.createOrRestore("alpha", "", "work").project();
        sessionIn(stored, "s-1", 100.0D);
        handler.removeProject(request("project.remove", "project_id", stored.projectId()));

        HandlerResult list = handler.listProjects(request("project.list"));
        assertThat(ids(projectList(list))).doesNotContain(stored.projectId());

        HandlerResult info = handler.getProject(request("project.info", "project_id", stored.projectId()));
        assertThat(info.getCode()).isEqualTo(E2A_NOT_FOUND);

        HandlerResult listed = handler.listProjectSessions(request("project.get_sessions",
                "project_id", stored.projectId()));
        assertThat(listed.getCode()).isEqualTo(E2A_NOT_FOUND);

        HandlerResult restore = handler.restoreProject(request("project.restore", "project_id",
                stored.projectId()));
        assertThat(restore.isSuccess()).isTrue();
        assertThat(projects.get(stored.projectId()).orElseThrow().isHidden()).isFalse();

        HandlerResult infoAfter = handler.getProject(request("project.info", "project_id",
                stored.projectId()));
        assertThat(infoAfter.isSuccess()).isTrue();
    }

    @Test
    void restoreOfAVisibleProjectIsAConflict() {
        ProjectMetadata stored = projects.createOrRestore("alpha", "", "work").project();

        HandlerResult result = handler.restoreProject(request("project.restore", "project_id",
                stored.projectId()));

        assertThat(result.getCode()).isEqualTo("CONFLICT");
    }

    /**
     * Builds a request context with alternating parameter name and value arguments.
     *
     * @param method the method of the request
     * @param pairs the request parameters, as alternating names and values
     * @return the request context
     */
    private static E2ARequestContext request(String method, Object... pairs) {
        java.util.LinkedHashMap<String, Object> params = new java.util.LinkedHashMap<>();
        for (int index = 0; index + 1 < pairs.length; index += 2) {
            params.put(String.valueOf(pairs[index]), pairs[index + 1]);
        }
        return new E2ARequestContext(method, params, null, "r-" + method, "u1", "web", false,
                new java.util.LinkedHashMap<>());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> projectList(HandlerResult result) {
        return (List<Map<String, Object>>) result.getResult().get("projects");
    }

    private static List<String> ids(List<Map<String, Object>> entries) {
        return entries.stream().map(entry -> String.valueOf(entry.get("project_id"))).toList();
    }

    /**
     * Creates one session bound to the project, stamps it with a user message, answers its id.
     *
     * @param project the project the session is bound to
     * @param token the token that identifies the session in this test; also the text of its user message
     * @param at the timestamp of the user message
     * @return the id of the session
     */
    private String sessionIn(ProjectMetadata project, String token, double at) {
        SessionCreateRequest createRequest = new SessionCreateRequest(token, "web", "u1", "", "agent",
                project.workMode(), "", project.projectId(), project.projectDir());
        String sessionId = sessions.create(createRequest).metadata().sessionId();
        sessions.appendHistory(sessionId, HistoryRecord.user("r-" + token, "web", "message " + token, at));
        return sessionId;
    }


    /**
     * Creates one cron execution session in the project, stamps it with a user message, answers its id.
     *
     * @param project the project the session is bound to
     * @param token the token that identifies the session in this test
     * @param cronId the scheduled task identifier stored on the session
     * @param at the timestamp of the user message
     * @return the id of the created session
     */
    private String cronSessionIn(ProjectMetadata project, String token, String cronId, double at) {
        return cronSessionIn(project.workMode(), project.projectId(), token, cronId, at);
    }

    /**
     * Creates one cron execution session for a work mode and project id, answers its id.
     *
     * @param workMode the work mode of the session
     * @param projectId the project id the session is bound to
     * @param token the token that identifies the session in this test
     * @param cronId the scheduled task identifier stored on the session
     * @param at the timestamp of the user message
     * @return the id of the created session
     */
    private String cronSessionIn(String workMode, String projectId, String token, String cronId, double at) {
        SessionCreateRequest createRequest = new SessionCreateRequest(token, "web", "u1", "", "agent",
                workMode, "", projectId, "", cronId);
        String sessionId = sessions.create(createRequest).metadata().sessionId();
        sessions.appendHistory(sessionId, HistoryRecord.user("r-" + token, "web", "message " + token, at));
        return sessionId;
    }

    private static List<String> sessionIds(HandlerResult result) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> listed = (List<Map<String, Object>>) result.getResult().get("sessions");
        return listed.stream().map(entry -> String.valueOf(entry.get("session_id"))).toList();
    }
}
