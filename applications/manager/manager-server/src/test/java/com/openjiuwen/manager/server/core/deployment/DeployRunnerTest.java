/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Port of tests/unit_tests/manager/test_deployment_runner.py (runner part: fake deploy.sh with JSON progress,
 * failure, cancellation, timeout, log truncation, two-step undeploy and the OpenShift token channel).
 *
 * <p>The executor-side cases of that Python file ({@code reconcile_stale}, {@code _execute_task}) live in
 * {@link ServiceTest}.
 *
 * @since 2026-12-18
 */
class DeployRunnerTest {
    private static final String TASK_TABLE = DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF.tableName();

    private static final String LOG_TABLE = DeploymentModels.DEPLOYMENT_LOG_TABLE_DEF.tableName();

    /** The {@code fast_ticks} fixture of the Python test. */
    private static final DeployRunner.Timing FAST = new DeployRunner.Timing(0.05, 0.2, 0.5, 0.1, 2.0, 30.0, 1);

    private static final String ENV_CONTENT = "NAMESPACE=\"ns-run\"\n";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private Settings settings;

    private Toolkit toolkit;

    private Path toolDir;

    @BeforeEach
    void setUp() throws IOException {
        handler = DeploymentTestSupport.openSqlite(tmp);
        settings = DeploymentTestSupport.settings();
        toolDir = Files.createDirectories(tmp.resolve("tool"));
        toolkit = mock(Toolkit.class);
        when(toolkit.resolveToolDir()).thenReturn(toolDir);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private Map<String, Object> makeTask(String deploymentId) {
        OffsetDateTime now = OffsetDateTime.now(Clock.systemUTC());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("deployment_id", deploymentId);
        row.put("namespace", "ns-run");
        row.put("cluster_name", "run-instance");
        row.put("deploy_mode", "full");
        row.put("status", "running");
        row.put("phase", "validate");
        row.put("created_by", "tester");
        row.put("created_at", now);
        row.put("updated_at", now);
        row.put("started_at", now);
        row.put("heartbeat_at", now);
        handler.create(TASK_TABLE, row);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("deployment_id", deploymentId);
        task.put("namespace", "ns-run");
        task.put("cluster_name", "run-instance");
        task.put("deploy_mode", "full");
        task.put("params", new LinkedHashMap<>());
        task.put("defaults_snapshot", new LinkedHashMap<>());
        task.put("created_by", "tester");
        return task;
    }

    private void writeScript(String... lines) throws IOException {
        Files.writeString(toolDir.resolve("deploy.sh"), "#!/usr/bin/env bash\n" + String.join("\n", lines) + "\n",
            StandardCharsets.UTF_8);
    }

    private static String event(String json) {
        return "echo '@@DEPLOY_JSON@@" + json + "'";
    }

    private DeployRunner runner(Map<String, Object> task, String action) {
        return new DeployRunner(handler, task, ENV_CONTENT, null, action,
            new DeployRunner.Deps(settings, toolkit, Clock.systemUTC())).withTiming(FAST);
    }

    private Map<String, Object> taskRow(String deploymentId) {
        return handler.get(TASK_TABLE, Map.of("deployment_id", deploymentId)).orElseThrow();
    }

    private List<Map<String, Object>> logs(String deploymentId) {
        return handler.listRecords(LOG_TABLE, Map.of("deployment_id", deploymentId), 100, 0,
            List.of(Map.entry("seq", false)));
    }

    private List<String> logContents(String deploymentId) {
        return logs(deploymentId).stream().map(r -> String.valueOf(r.get("content"))).collect(Collectors.toList());
    }

    private static Map<String, Object> runInBackground(FutureTask<Map<String, Object>> future, long timeoutSeconds)
        throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(timeoutSeconds, TimeUnit.SECONDS);
    }

    @Test
    @SuppressWarnings("unchecked")
    void run_successScript_persistsProgressAndLogs() throws IOException {
        // Given
        writeScript(
            event("{\"event\":\"phase\",\"phase\":\"validate\",\"state\":\"ok\"}"),
            "printf 'plain \\033[36mansi\\033[0m line\\n'",
            event("{\"event\":\"component\",\"component\":\"secret\",\"index\":\"1\",\"total\":\"5\","
                + "\"state\":\"start\"}"),
            event("{\"event\":\"component\",\"component\":\"secret\",\"index\":\"1\",\"total\":\"5\","
                + "\"state\":\"ok\"}"),
            "echo \"ENVFILE=$DEPLOY_ENV_FILE\"",
            "test -d \"$DEPLOY_CONF_DIR\" && echo \"CONFDIR_OK\"",
            "test \"$DEPLOY_JSON_PROGRESS\" = 1 && echo \"JSONPROG_OK\"",
            "grep -q '^NAMESPACE=\"ns-run\"$' \"$DEPLOY_ENV_FILE\" && echo \"ENVCUSTOM_OK\"",
            event("{\"event\":\"summary\",\"status\":\"success\",\"elapsed\":\"1\"}"),
            "exit 0");
        Map<String, Object> task = makeTask("dp-run-1");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("success");
        assertThat(result.get("error_summary")).isNull();
        Map<String, Object> row = taskRow("dp-run-1");
        assertThat(row.get("status")).isEqualTo("success");
        assertThat(row.get("phase")).isEqualTo("finished");
        Map<String, Object> progress = (Map<String, Object>) row.get("progress");
        assertThat((Map<String, Object>) progress.get("phases")).containsEntry("validate", "ok");
        Map<String, Object> components = (Map<String, Object>) progress.get("components");
        assertThat((Map<String, Object>) components.get("secret")).containsEntry("state", "ok");
        assertThat(progress.get("log_truncated")).isEqualTo(false);
        List<String> contents = logContents("dp-run-1");
        assertThat(contents).anyMatch(c -> c.contains("ansi") && !c.contains("\u001b"));
        assertThat(contents).contains("CONFDIR_OK", "JSONPROG_OK", "ENVCUSTOM_OK");
        List<Integer> seqs = logs("dp-run-1").stream().map(r -> ((Number) r.get("seq")).intValue())
            .collect(Collectors.toList());
        assertThat(seqs).isSorted();
    }

    @Test
    void run_failEvent_capturesFailMessage() throws IOException {
        // Given
        writeScript(
            event("{\"event\":\"component\",\"component\":\"gateway\",\"index\":\"4\",\"total\":\"5\","
                + "\"state\":\"fail\",\"message\":\"gateway 就绪等待超时\"}"),
            event("{\"event\":\"summary\",\"status\":\"failed\",\"elapsed\":\"9\"}"),
            "exit 1");
        Map<String, Object> task = makeTask("dp-run-fail");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("failed");
        assertThat(String.valueOf(result.get("error_summary"))).contains("gateway 就绪等待超时");
        Map<String, Object> row = taskRow("dp-run-fail");
        assertThat(row.get("status")).isEqualTo("failed");
        assertThat(((Number) row.get("exit_code")).intValue()).isEqualTo(1);
    }

    @Test
    void run_cancelRequested_killsProcessGroup() throws Exception {
        // Given
        writeScript("sleep 300");
        Map<String, Object> task = makeTask("dp-run-cancel");
        FutureTask<Map<String, Object>> future = new FutureTask<>(() -> runner(task, "up").run());
        Thread thread = new Thread(future, "deploy-runner-test-cancel");
        thread.start();
        Thread.sleep(600);

        // When
        handler.update(TASK_TABLE, Map.of("deployment_id", "dp-run-cancel"), Map.of("cancel_requested", true));
        Map<String, Object> result = runInBackground(future, 15);

        // Then
        assertThat(result.get("status")).isEqualTo("cancelled");
    }

    @Test
    void run_budgetExceeded_terminatesAsTimeout() throws Exception {
        // Given
        when(settings.deployTaskTimeoutSeconds()).thenReturn(1);
        writeScript("sleep 300");
        Map<String, Object> task = makeTask("dp-run-timeout");
        FutureTask<Map<String, Object>> future = new FutureTask<>(() -> runner(task, "up").run());
        new Thread(future, "deploy-runner-test-timeout").start();

        // When
        Map<String, Object> result = runInBackground(future, 20);

        // Then
        assertThat(result.get("status")).isEqualTo("failed");
        assertThat(String.valueOf(result.get("error_summary"))).contains("超时");
    }

    @Test
    @SuppressWarnings("unchecked")
    void run_tooManyLines_marksTruncationAndStops() throws IOException {
        // Given
        when(settings.deployLogMaxLines()).thenReturn(5);
        writeScript("for i in $(seq 1 50); do echo line-$i; done");
        Map<String, Object> task = makeTask("dp-run-trunc");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("success");
        List<String> contents = logContents("dp-run-trunc");
        assertThat(contents.size()).isLessThanOrEqualTo(7);
        assertThat(contents).anyMatch(c -> c.contains("已截断"));
        Map<String, Object> progress = (Map<String, Object>) taskRow("dp-run-trunc").get("progress");
        assertThat(progress.get("log_truncated")).isEqualTo(true);
    }

    @Test
    void run_missingDeployScript_marksFailed() {
        // Given: no deploy.sh in the tool tree
        Map<String, Object> task = makeTask("dp-run-missing");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("failed");
        assertThat(String.valueOf(result.get("error_summary"))).contains("部署工具不可用");
    }

    @Test
    void run_jsonEvent_parsedAsProgress() throws IOException {
        // Given
        writeScript(event("{\"event\":\"phase\",\"phase\":\"render\",\"state\":\"ok\"}") + " && exit 0");
        Map<String, Object> task = makeTask("dp-run-json");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("success");
        assertThat(logContents("dp-run-json")).noneMatch(c -> c.startsWith("@@DEPLOY_JSON@@"));
    }

    @Test
    void run_invalidJsonEvent_keptAsLogLine() throws IOException {
        // Given
        writeScript("echo '@@DEPLOY_JSON@@{not json'", "exit 0");
        Map<String, Object> task = makeTask("dp-run-badjson");

        // When
        runner(task, "up").run();

        // Then
        assertThat(logContents("dp-run-badjson")).contains("@@DEPLOY_JSON@@{not json");
    }

    @Test
    void run_nonObjectJsonEvent_failsLikePythonAttributeError() throws IOException {
        // Given: Python calls event.get(...) on a list and fails with AttributeError
        writeScript("echo '@@DEPLOY_JSON@@[1,2]'", "exit 0");
        Map<String, Object> task = makeTask("dp-run-list");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("failed");
        assertThat(result.get("error_summary")).isEqualTo("部署执行异常: 'list' object has no attribute 'get'");
    }

    @Test
    void run_downAction_rendersThenUndeploys() throws IOException {
        // Given
        writeScript(
            "echo \"ARGS: $*\"",
            event("{\"event\":\"summary\",\"status\":\"success\",\"elapsed\":\"1\"}"),
            "exit 0");
        Map<String, Object> task = makeTask("dp-run-down");

        // When
        Map<String, Object> result = runner(task, "down").run();

        // Then
        assertThat(result.get("status")).isEqualTo("success");
        List<String> contents = logContents("dp-run-down");
        assertThat(contents).contains("ARGS: -n ns-run up --render-only", "ARGS: -n ns-run down");
        assertThat(contents).doesNotContain("ARGS: -n ns-run up");
    }

    @Test
    void run_openshiftToken_injectedIntoSubprocessOnly() throws IOException {
        // Given
        when(settings.deployClusterType()).thenReturn("openshift");
        Path tokenFile = toolDir.resolve("token");
        Files.writeString(tokenFile, "sha256~secret-token", StandardCharsets.UTF_8);
        when(settings.deployToken()).thenReturn(tokenFile.toString());
        writeScript(
            "echo \"TOKEN_IN_ENV=$([ -n \"$TOKEN\" ] && echo yes || echo no)\"",
            "grep -q \"^TOKEN=\" \"$DEPLOY_ENV_FILE\" && echo ENVFILE_HAS_TOKEN || echo ENVFILE_CLEAN",
            event("{\"event\":\"summary\",\"status\":\"success\",\"elapsed\":\"1\"}"),
            "exit 0");
        Map<String, Object> task = makeTask("dp-ocp-token");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("success");
        assertThat(logContents("dp-ocp-token")).contains("TOKEN_IN_ENV=yes", "ENVFILE_CLEAN");
    }

    @Test
    void run_openshiftTokenMissing_failsFast() {
        // Given
        when(settings.deployClusterType()).thenReturn("openshift");
        when(settings.deployToken()).thenReturn("");
        Map<String, Object> task = makeTask("dp-ocp-notoken");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("failed");
        assertThat(String.valueOf(result.get("error_summary"))).contains("token 文件缺失");
    }

    @Test
    void run_noFailEvent_fallsBackToLogTail() throws IOException {
        // Given: bash-level failure without a structured fail event
        writeScript("echo first", "echo \"boom happened\"", "exit 3");
        Map<String, Object> task = makeTask("dp-run-tail");

        // When
        Map<String, Object> result = runner(task, "up").run();

        // Then
        assertThat(result.get("status")).isEqualTo("failed");
        assertThat(result.get("error_summary")).isEqualTo("first | boom happened");
        assertThat(((Number) taskRow("dp-run-tail").get("exit_code")).intValue()).isEqualTo(3);
    }
}
