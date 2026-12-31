/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.security.PermissionLevel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.Optional;
import java.util.function.Predicate;

/**
 * End-to-end tests of the A4P runtime: interactive authorization, reprepare, cron gate and timeout.
 *
 * @since 2026-12-30
 */
class A4PRuntimeTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T08:00:00Z"), ZoneOffset.UTC);
    private static final A4PAuthorizerRoute ROUTE = new A4PAuthorizerRoute("s1", "default", "agent", "default", "ws1");

    @TempDir
    Path directory;

    private final List<A4PPushPublisher.PushMessage> pushes = Collections.synchronizedList(new ArrayList<>());
    private final A4PPushPublisher publisher = message -> {
        pushes.add(message);
        return true;
    };
    private A4PRuntime runtime;
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        runtime = new A4PRuntime(directory, CLOCK, publisher);
        runtime.setGlobalConfig(true, Map.of());
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "manual"));
        runtime.bindSessionConfig("s1", Map.of("enabled", true),
                Map.of("enabled", true, "mode", "manual"), "req1");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        runtime.activate(new A4PExecutionData("req1", "s1", "web", "agent", metadata, ROUTE, "user1"));
        AtomicInteger counter = new AtomicInteger();
        executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(8), runnable -> {
                    Thread thread = new Thread(runnable, "a4p-test-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((failedThread, failure) -> {
                    });
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        runtime.cancelAllPending("test finished", "A4P_AUTHORIZATION_CANCELLED");
    }

    @Test
    void interactiveAuthorizationTokenGatesLaterCalls() throws Exception {
        List<Map<String, Object>> actions = List.of(action("bash", Map.of("command", "echo hi")));
        Future<Map<String, Object>> pending = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", actions, null, "", null, "test", null)));
        A4PPushPublisher.PushMessage request = awaitPush(message ->
                "a4p.authorization_request".equals(message.payload().get("event_type")));
        String requestId = A4PJson.text(request.payload().get("requestId"));
        assertThat(request.agentRefMode()).isEqualTo("agent");
        assertThat(request.sessionId()).isEqualTo("s1");

        Map<String, Object> complete = runtime.broker().complete(requestId, ROUTE);
        assertThat(complete).containsEntry("ok", true).containsEntry("requestId", requestId);
        Map<String, Object> result = pending.get(3, TimeUnit.SECONDS);
        assertThat(result).containsEntry("ok", true).containsEntry("approved", true)
                .containsEntry("partial", false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> permitted = (List<Map<String, Object>>) result.get("permittedActions");
        assertThat(permitted).hasSize(1);

        assertThat(runtime.findValidIntentToken("s1", "agent", "bash", Map.of("command", "echo hi"))).isNotEmpty();
        assertThat(runtime.findValidIntentToken("s1", "agent", "bash", Map.of("command", "rm -rf /"))).isEmpty();
        assertThat(runtime.decide("s1", "bash", Map.of("command", "echo hi")).outcome())
                .isEqualTo(A4PPermissionGate.Outcome.APPROVE);
        A4PPermissionGate.Decision denied = runtime.decide("s1", "bash", Map.of("command", "rm -rf /"));
        assertThat(denied.outcome()).isEqualTo(A4PPermissionGate.Outcome.REJECT);
        assertThat(denied.code()).isEqualTo("A4P_SCOPE_DENIED");
        assertThat(runtime.decide("s1", A4PRuntime.INTENT_TOOL_NAME, Map.of()).outcome())
                .isEqualTo(A4PPermissionGate.Outcome.APPROVE);
    }

    @Test
    void reprepare_narrowsScopeAndReturnsPartialResult() throws Exception {
        List<Map<String, Object>> actions = List.of(
                action("bash", Map.of("command", "echo one")),
                action("bash", Map.of("command", "echo two")));
        Future<Map<String, Object>> pending = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", actions, null, "", null, "test", null)));
        A4PPushPublisher.PushMessage first = awaitPush(message ->
                "a4p.authorization_request".equals(message.payload().get("event_type")));
        String firstId = A4PJson.text(first.payload().get("requestId"));
        Map<String, Object> re = runtime.broker().reprepare(firstId, ROUTE, List.of(0));
        assertThat(re).containsEntry("ok", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> snapshot = (Map<String, Object>) re.get("pending");
        String secondId = A4PJson.text(snapshot.get("requestId"));
        assertThat(secondId).isNotEqualTo(firstId);
        A4PPushPublisher.PushMessage second = awaitPush(message ->
                "a4p.authorization_request".equals(message.payload().get("event_type"))
                        && !firstId.equals(message.payload().get("requestId")));
        assertThat(second.payload().get("replacesRequestId")).isEqualTo(firstId);

        assertThat(runtime.broker().complete(firstId, ROUTE)).containsEntry("ok", false);
        assertThat(runtime.broker().complete(secondId, ROUTE)).containsEntry("ok", true);
        Map<String, Object> result = pending.get(3, TimeUnit.SECONDS);
        assertThat(result).containsEntry("ok", true).containsEntry("approved", true)
                .containsEntry("partial", true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> unapproved = (List<Map<String, Object>>) result.get("unapprovedActions");
        assertThat(unapproved).hasSize(1);
        assertThat(runtime.findValidIntentToken("s1", "agent", "bash", Map.of("command", "echo one"))).isNotEmpty();
        assertThat(runtime.findValidIntentToken("s1", "agent", "bash", Map.of("command", "echo two"))).isEmpty();
    }

    @Test
    void cronExecutionWithoutToken_failsClosedAndWithTokenAllowsScope() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        metadata.put("cron", Map.of("job_id", "job-1"));
        A4PAuthorizerRoute route = new A4PAuthorizerRoute("s2", "default", "agent", "default", "");
        runtime.bindSessionConfig("s2", Map.of("enabled", true),
                Map.of("enabled", true, "mode", "manual"), "cron-1");
        runtime.activate(new A4PExecutionData("cron-job-1:1700000000", "s2", "web", "agent", metadata, route,
                "user1"));

        A4PPermissionGate.Decision denied = runtime.decide("s2", "bash", Map.of("command", "echo hi"));
        assertThat(denied.outcome()).isEqualTo(A4PPermissionGate.Outcome.REJECT);
        assertThat(denied.code()).isEqualTo("A4P_CRON_SCOPE_DENIED");
        assertThat(denied.feedback()).contains("[A4P_CRON_SCOPE_DENIED]", "job-1", "bash");

        List<Map<String, Object>> actions = List.of(action("bash", Map.of("command", "echo hi")));
        A4PIntentMandate.CreateSpec spec = new A4PIntentMandate.CreateSpec(A4PRuntime.DEFAULT_SERVER_ID, "agent",
                actions, null, 3600, null, false, null, null);
        Map<String, Object> mandate = A4PIntentMandate.create(spec, CLOCK);
        Map<String, Object> token = A4PIntentToken.issue(A4PIntentMandate.approveUserMandate(mandate),
                A4PExecutionData.INTERNAL_A4P_USER_ID, CLOCK);
        runtime.storeCronIntentToken("job-1", token);
        assertThat(runtime.cronIntentAuthorizationSummary("job-1")).containsEntry("cronJobId", "job-1");
        assertThat(runtime.decide("s2", "bash", Map.of("command", "echo hi")).outcome())
                .isEqualTo(A4PPermissionGate.Outcome.APPROVE);
        assertThat(runtime.decide("s2", "bash", Map.of("command", "other")).outcome())
                .isEqualTo(A4PPermissionGate.Outcome.REJECT);
    }

    @Test
    void authorizationTimeout_emitsTerminalEvent() throws Exception {
        List<A4PPushPublisher.PushMessage> events = Collections.synchronizedList(new ArrayList<>());
        A4PWebAuthorizerBroker broker = new A4PWebAuthorizerBroker(1, message -> {
            events.add(message);
            return true;
        });
        Map<String, Object> uiContext = Map.of("kind", "intent", "sessionId", "s1", "channelId", "web");
        List<Map<String, Object>> actions = List.of(action("bash", Map.of("command", "pwd")));
        A4PIntentMandate.CreateSpec spec = new A4PIntentMandate.CreateSpec("local://test", "agent", actions,
                null, 3600, null, false, null, null);
        Map<String, Object> mandate = A4PIntentMandate.create(spec, CLOCK);
        A4PWebAuthorizerBroker.WebAuthorizationRequest request = new A4PWebAuthorizerBroker.WebAuthorizationRequest(
                "mdt_1", mandate, Map.of(), uiContext, ROUTE, actions, List.of(0), null, null);
        A4PWebAuthorizerBroker.AuthorizationResponse response = broker.requestAuthorization(request);
        assertThat(response.isApproved()).isFalse();
        assertThat(response.rejectReason()).isEqualTo("A4P authorization timed out");
        A4PPushPublisher.PushMessage terminated = events.stream()
                .filter(message -> "a4p.authorization_terminated".equals(message.payload().get("event_type")))
                .findFirst().orElseThrow();
        assertThat(terminated.payload()).containsEntry("code", "A4P_AUTHORIZATION_TIMEOUT")
                .containsEntry("requestId", "mdt_1");
    }

    @Test
    void executionRegistry_buildsRouteAndCronMetadataFromRequest() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "app1");
        metadata.put("ws_id", "ws-9");
        metadata.put("agent_ref", Map.of("mode", "agent.code.normal", "id", "coder"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("cron", Map.of("job_id", "job-7"));
        A4PExecutionData data = A4PExecutionRegistry.build(new A4PExecutionRegistry.TurnInput(
                "cron-job-7:1700000000", "s7", "web", "coder", "user7", metadata, params, "chat.send"));
        assertThat(data.isCronExecution()).isTrue();
        assertThat(data.cronJobId()).isEqualTo("job-7");
        assertThat(data.route()).isNull();

        Map<String, Object> interactive = new LinkedHashMap<>();
        interactive.put("app_id", "default");
        interactive.put("ws_id", "ws-1");
        interactive.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        A4PExecutionData web = A4PExecutionRegistry.build(new A4PExecutionRegistry.TurnInput(
                "r1", "s1", "web", "", "u1", interactive, Map.of("mode", "agent"), "chat.send"));
        assertThat(web.isInteractiveWeb()).isTrue();
        assertThat(web.route()).isEqualTo(new A4PAuthorizerRoute("s1", "default", "agent", "default", "ws-1"));
        assertThat(web.cronJobId()).isEmpty();
    }

    @Test
    void cronIntentTokenStore_fallsBackToCronJobIdInRequestId() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("cron", "{}");
        A4PExecutionData data = A4PExecutionRegistry.build(new A4PExecutionRegistry.TurnInput(
                "cron-job-9:1700000000", "s9", "web", "", "u9", metadata, Map.of(), "chat.send"));
        assertThat(data.cronJobId()).isEqualTo("job-9");
    }

    @Test
    void request_policyAllowedAction_isPermittedWithoutACard() {
        A4PPolicyPreflight allowing = (sessionId, toolName, arguments) -> Optional.of(PermissionLevel.ALLOW);
        Map<String, Object> action = action("bash", Map.of("command", "pwd"));

        Map<String, Object> result = runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(action), null, "", null, "test", allowing));

        assertThat(result).containsEntry("ok", true).containsEntry("authorizationRequired", false)
                .containsEntry("approved", false).containsEntry("token", null);
        assertThat(result.get("permittedActions")).isEqualTo(List.of(publicAction(action)));
        assertThat(result.get("unapprovedActions")).isEqualTo(List.of());
        assertThat(result.get("deniedActions")).isEqualTo(List.of());
        assertThat(pushes).isEmpty();
        assertThat(runtime.registry().getAttempt("s1").orElseThrow().status())
                .isEqualTo(A4PExecutionRegistry.STATUS_APPROVED);
    }

    @Test
    void request_policyDeniedAction_blocksTheRequestWithoutACard() {
        Map<String, Object> denied = action("acp_chat", Map.of("agent", "external-agent"));
        Map<String, Object> needsApproval = action("bash", Map.of("command", "date"));
        Map<String, Object> allowed = action("bash", Map.of("command", "pwd"));
        A4PPolicyPreflight preflight = (sessionId, toolName, arguments) -> Optional.of(
                "acp_chat".equals(toolName) ? PermissionLevel.DENY
                        : "pwd".equals(arguments.get("command")) ? PermissionLevel.ALLOW : PermissionLevel.ASK);

        Map<String, Object> result = runtime.requestIntentAuthorization(new A4PRuntime.IntentRequest("s1", "web",
                "agent", List.of(denied, needsApproval, allowed), null, "", null, "test", preflight));

        assertThat(result).containsEntry("ok", false).containsEntry("code", "A4P_ACTION_POLICY_DENIED")
                .containsEntry("authorizationRequired", false)
                .containsEntry("error", "Permission policy denies candidate actions; revise the plan before "
                        + "requesting authorization");
        assertThat(result.get("deniedActions")).isEqualTo(List.of(publicAction(denied)));
        assertThat(result.get("permittedActions")).isEqualTo(List.of(publicAction(allowed)));
        assertThat(result.get("unapprovedActions")).isEqualTo(List.of(publicAction(needsApproval)));
        assertThat(pushes).isEmpty();
        assertThat(runtime.registry().getAttempt("s1").orElseThrow().status())
                .isEqualTo(A4PExecutionRegistry.STATUS_FAILED);
    }

    @Test
    void request_mixedActions_asksOnlyAboutUncoveredAskActions() throws Exception {
        Map<String, Object> allowed = action("bash", Map.of("command", "pwd"));
        Map<String, Object> needsApproval = action("bash", Map.of("command", "rm /tmp/a4p-test.txt"));
        A4PPolicyPreflight preflight = (sessionId, toolName, arguments) -> Optional.of(
                "pwd".equals(arguments.get("command")) ? PermissionLevel.ALLOW : PermissionLevel.ASK);
        Future<Map<String, Object>> pending = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(allowed, needsApproval), null, "", null,
                        "test", preflight)));

        A4PPushPublisher.PushMessage request = awaitPush(message -> isAuthorizationRequest(message));
        assertThat(request.payload().get("originalActions")).isEqualTo(List.of(needsApproval));
        String requestId = A4PJson.text(request.payload().get("requestId"));
        assertThat(runtime.broker().complete(requestId, ROUTE)).containsEntry("ok", true);
        Map<String, Object> result = pending.get(3, TimeUnit.SECONDS);

        assertThat(result).containsEntry("ok", true).containsEntry("authorizationRequired", true)
                .containsEntry("approved", true).containsEntry("partial", false);
        assertThat(result.get("permittedActions"))
                .isEqualTo(List.of(publicAction(allowed), publicAction(needsApproval)));
        assertThat(result.get("unapprovedActions")).isEqualTo(List.of());
    }

    @Test
    void request_askActionCoveredByAToken_isNotAskedForAgain() throws Exception {
        Map<String, Object> action = action("bash", Map.of("command", "echo hi"));
        A4PPolicyPreflight asking = (sessionId, toolName, arguments) -> Optional.of(PermissionLevel.ASK);
        Future<Map<String, Object>> first = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(action), null, "", null, "test", asking)));
        String requestId = A4PJson.text(awaitPush(this::isAuthorizationRequest).payload().get("requestId"));
        runtime.broker().complete(requestId, ROUTE);
        assertThat(first.get(3, TimeUnit.SECONDS)).containsEntry("approved", true);

        // Given the token the approval issued, the same request needs no second card.
        Map<String, Object> second = runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(action), null, "", null, "test", asking));

        assertThat(second).containsEntry("ok", true).containsEntry("authorizationRequired", false);
        assertThat(second.get("permittedActions")).isEqualTo(List.of(publicAction(action)));
        assertThat(pushes.stream().filter(this::isAuthorizationRequest).count()).isEqualTo(1L);
    }

    @Test
    void request_actionWithoutAReliableLevel_staysInTheRequest() throws Exception {
        List<String> evaluated = new ArrayList<>();
        A4PPolicyPreflight unknown = (sessionId, toolName, arguments) -> {
            evaluated.add(toolName);
            return Optional.empty();
        };
        Map<String, Object> action = action("bash", Map.of("command", "date"));
        Future<Map<String, Object>> pending = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(action), null, "", null, "test", unknown)));

        A4PPushPublisher.PushMessage request = awaitPush(this::isAuthorizationRequest);
        runtime.broker().reject(A4PJson.text(request.payload().get("requestId")), ROUTE, "test");

        assertThat(evaluated).isEqualTo(List.of("bash"));
        assertThat(pending.get(3, TimeUnit.SECONDS)).containsEntry("ok", false).containsEntry("approved", false)
                .containsEntry("authorizationRequired", true);
        assertThat(pending.get(3, TimeUnit.SECONDS).get("unapprovedActions"))
                .isEqualTo(List.of(publicAction(action)));
    }

    @Test
    void request_patternAction_isNeverEvaluatedAsOneCall() throws Exception {
        List<String> evaluated = new ArrayList<>();
        A4PPolicyPreflight preflight = (sessionId, toolName, arguments) -> {
            evaluated.add(toolName);
            return Optional.of(PermissionLevel.ALLOW);
        };
        Map<String, Object> pattern = action("write_file", Map.of("file_path", "/reports/*.md"));
        executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(pattern), null, "", null, "test",
                        preflight)));

        // A pattern stands for several calls: neither the policy nor a token can speak for it, so the user is asked.
        awaitPush(this::isAuthorizationRequest);
        assertThat(evaluated).isEmpty();
    }

    @Test
    void request_cronScope_keepsItsCompleteScopeWhateverTheSessionAllows() throws Exception {
        List<String> evaluated = new ArrayList<>();
        A4PPolicyPreflight preflight = (sessionId, toolName, arguments) -> {
            evaluated.add(toolName);
            return Optional.of(PermissionLevel.ALLOW);
        };
        Map<String, Object> action = action("bash", Map.of("command", "pwd"));
        Future<Map<String, Object>> pending = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", List.of(action), null, "job-1",
                        Map.of("type", "cronJob", "cronJobId", "job-1"), "test", preflight)));

        A4PPushPublisher.PushMessage request = awaitPush(this::isAuthorizationRequest);
        assertThat(request.payload().get("originalActions")).isEqualTo(List.of(action));
        runtime.broker().reject(A4PJson.text(request.payload().get("requestId")), ROUTE, "test");

        // A future run of the job cannot inherit what the policy of this session allows.
        assertThat(evaluated).isEmpty();
        assertThat(pending.get(3, TimeUnit.SECONDS)).containsEntry("cronJobId", "job-1");
    }

    private boolean isAuthorizationRequest(A4PPushPublisher.PushMessage message) {
        return "a4p.authorization_request".equals(message.payload().get("event_type"));
    }

    private static Map<String, Object> publicAction(Map<String, Object> action) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", action.get("name"));
        out.put("params", action.get("params"));
        return out;
    }

    private A4PPushPublisher.PushMessage awaitPush(Predicate<A4PPushPublisher.PushMessage> filter)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            synchronized (pushes) {
                for (A4PPushPublisher.PushMessage message : pushes) {
                    if (filter.test(message)) {
                        return message;
                    }
                }
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("no matching A4P push event within 3s");
    }

    private static Map<String, Object> action(String name, Map<String, Object> params) {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("name", name);
        action.put("params", params);
        action.put("allowExtraParams", true);
        return action;
    }
}
