/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests of the A4P intent authorization tool validation and cron target checks.
 *
 * @since 2026-12-30
 */
class A4PToolsTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T08:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path directory;

    @Test
    void execute_invalidActions_returnsStableScopeErrors() {
        Map<String, Object> unsupported = A4PTools.execute(access(), "s1", Map.of("actions",
                List.of(Map.of("name", "unknown_tool", "params", Map.of("x", "y")))));
        assertThat(unsupported).containsEntry("ok", false).containsEntry("code", "A4P_ACTION_SCOPE_UNSUPPORTED");

        Map<String, Object> missingParams = A4PTools.execute(access(), "s1", Map.of("actions",
                List.of(Map.of("name", "bash"))));
        assertThat(missingParams).containsEntry("ok", false).containsEntry("code", "A4P_ACTION_SCOPE_INVALID")
                .containsKey("actionIndex");

        String invalidDirectory = directory.toString() + "/dir*/out.md";
        Map<String, Object> directoryWrite = A4PTools.execute(access(), "s1", Map.of("actions",
                List.of(Map.of("name", "write_file", "params", Map.of("file_path", invalidDirectory)))));
        assertThat(directoryWrite).containsEntry("ok", false).containsEntry("code", "A4P_ACTION_SCOPE_INVALID");

        String wildcardPath = directory.toString() + "/out/*.md";
        Map<String, Object> wildcardWrite = A4PTools.execute(access(), "s1", Map.of("actions",
                List.of(Map.of("name", "write_file", "params", Map.of("file_path", wildcardPath)))));
        assertThat(wildcardWrite).containsEntry("ok", false).containsEntry("code", "A4P_DISABLED");
    }

    @Test
    void execute_cronJobValidation_requiresExistingDisabledJob() throws Exception {
        HarnessCronBackend backend = mock(HarnessCronBackend.class);
        HarnessCronContext context = new HarnessCronContext("web", "s1", Map.of(), "agent");
        when(backend.getJob("job-enabled", context)).thenReturn(Map.of("id", "job-enabled", "name", "enabled",
                "enabled", true, "cron_expr", "0 0 9 * * * *", "timezone", "Asia/Shanghai"));
        when(backend.getJob("job-disabled", context)).thenReturn(Map.of("id", "job-disabled", "name", "disabled",
                "description", "desc", "enabled", false, "cron_expr", "0 0 9 * * * *",
                "timezone", "Asia/Shanghai"));
        when(backend.getJob("missing", context)).thenReturn(null);
        Map<String, Object> action = Map.of("name", "bash", "params", Map.of("command", "pwd"));

        Map<String, Object> missing = A4PTools.execute(cronAccess(backend, context), "s1",
                Map.of("actions", List.of(action), "cronJobId", "missing"));
        assertThat(missing).containsEntry("ok", false).containsEntry("code", "CRON_JOB_NOT_FOUND");

        Map<String, Object> enabled = A4PTools.execute(cronAccess(backend, context), "s1",
                Map.of("actions", List.of(action), "cronJobId", "job-enabled"));
        assertThat(enabled).containsEntry("ok", false).containsEntry("code", "CRON_JOB_MUST_BE_DISABLED");

        Map<String, Object> disabled = A4PTools.execute(cronAccess(backend, context), "s1",
                Map.of("actions", List.of(action), "cronJobId", "job-disabled"));
        assertThat(disabled).containsEntry("ok", false).containsEntry("code", "A4P_DISABLED");
    }

    @Test
    void createTool_invokesRuntimeWithSessionFromKwargs() throws Exception {
        List<A4PPushPublisher.PushMessage> pushes = Collections.synchronizedList(new ArrayList<>());
        A4PRuntime runtime = new A4PRuntime(directory, CLOCK, message -> {
            pushes.add(message);
            return true;
        });
        runtime.setGlobalConfig(true, Map.of());
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "manual"));
        runtime.bindSessionConfig("s1", Map.of("enabled", true),
                Map.of("enabled", true, "mode", "manual"), "req1");
        A4PAuthorizerRoute route = new A4PAuthorizerRoute("s1", "default", "agent", "default", "ws1");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        runtime.activate(new A4PExecutionData("req1", "s1", "web", "agent", metadata, route, "u1"));
        HarnessCronContext context = new HarnessCronContext("web", "s1", Map.of(), "agent");
        Tool tool = A4PTools.create(runtime, null, context).get(0);
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("s1");

        AtomicInteger counter = new AtomicInteger();
        ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(4), runnable -> {
                    Thread thread = new Thread(runnable, "a4p-tool-test-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((failedThread, failure) -> {
                    });
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        try {
            Map<String, Object> inputs = Map.of("actions", List.of(Map.of("name", "bash",
                    "params", Map.of("command", "echo hi"))));
            Future<Object> resultFuture = executor.submit(() -> tool.invoke(inputs, Map.of("session", session)));
            String requestId = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline && requestId == null) {
                synchronized (pushes) {
                    if (!pushes.isEmpty()) {
                        requestId = A4PJson.text(pushes.get(0).payload().get("requestId"));
                    }
                }
                if (requestId == null) {
                    Thread.sleep(10L);
                }
            }
            assertThat(requestId).isNotBlank();
            assertThat(runtime.broker().complete(requestId, route)).containsEntry("ok", true);
            Object result = resultFuture.get(3, TimeUnit.SECONDS);
            assertThat(result).isInstanceOf(Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) result;
            assertThat(map).containsEntry("ok", true).containsEntry("approved", true);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void createTool_describesTheScopeAnActionMayDeclare() {
        Tool tool = A4PTools.create(runtime(), null, null, null).get(0);
        Map<String, Object> schema = tool.getCard().getInputParams();
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        Map<String, Object> actions = (Map<String, Object>) properties.get("actions");
        Map<String, Object> item = (Map<String, Object>) actions.get("items");
        Map<String, Object> itemProperties = (Map<String, Object>) item.get("properties");
        String params = (String) ((Map<String, Object>) itemProperties.get("params")).get("description");

        assertThat(actions.get("description")).isEqualTo(
                "Non-empty list of candidate tool action scopes; the backend filters session requests.");
        assertThat(params).startsWith("Non-empty security-critical constraints using real tool schema keys. "
                        + "Supported tool fields: bash -> command, mcp_exec_command -> command, "
                        + "create_terminal -> cmd, write_file -> file_path, edit_file -> file_path, "
                        + "acp_chat -> agent, read_file -> file_path, list_files -> path, glob -> path, "
                        + "grep -> path. ")
                .contains("must use explicit absolute paths without '..' segments")
                .endsWith("Browsing or filename search does not grant read_file permission, and reading never "
                        + "grants writing.");
    }

    private A4PRuntime runtime() {
        return new A4PRuntime(directory, CLOCK, message -> true);
    }

    private A4PTools.Access access() {
        return new A4PTools.Access(runtime(), null, null, null);
    }

    private A4PTools.Access cronAccess(HarnessCronBackend backend, HarnessCronContext context) {
        return new A4PTools.Access(runtime(), null, backend, context);
    }
}
