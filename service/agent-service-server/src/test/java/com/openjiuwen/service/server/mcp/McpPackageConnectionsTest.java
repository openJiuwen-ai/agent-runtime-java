/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnectException;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.e2a.bridge.HandlerResult;

import com.fasterxml.jackson.databind.JsonNode;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Covers packages with a server and packages that only bring skills, from the RPC to the files and the chat turn.
 *
 * @since 2026-12-28
 */
@Timeout(30)
class McpPackageConnectionsTest {
    private static final String SECRET = "tok-1a2b3c4d";
    private static final Map<String, Object> AMAP = Map.of("name", "amap");
    private static final Map<String, Object> KEY = Map.of("name", "amap", "tokens", Map.of("KEY", SECRET));
    private static final String LOGIN = "\"credentials\":{\"type\":\"oauth\"},";

    @TempDir
    private Path dataRoot;
    private McpPackageFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new McpPackageFixture(dataRoot);
    }

    @Test
    void connect_tokenMissing_opensDialogWithTheTextsOfThePackage() throws IOException {
        fixture.tokenPackage(fixture.paths);
        // The value must come from the user, even if the process happens to have a variable of that name.
        fixture.environment.put("KEY", "env");

        Map<String, Object> answer = fixture.ok("mcp.connect", AMAP);

        assertThat(answer).isEqualTo(Map.ofEntries(Map.entry("type", "credentials_required"),
                Map.entry("name", "amap"), Map.entry("integration_type", "stdio-mcp"),
                Map.entry("credentials_required", true), Map.entry("required_tokens", List.of("KEY")),
                Map.entry("credential_kind", "token"), Map.entry("title", "T"), Map.entry("description", "D"),
                Map.entry("doc_url", "https://d"), Map.entry("doc_label", "L"),
                Map.entry("fields", Map.of("KEY", Map.of("label", "Key", "type", "password")))));
        assertThat(fixture.record("amap").isMissingNode()).isTrue();
        verify(fixture.connections, never()).connect(any(), any());
    }

    @Test
    void connect_savedToken_connectsStoresRecordAndOffersServerAndSkills() throws IOException {
        // Given
        fixture.tokenPackage(fixture.paths);
        assertThat(fixture.ok("mcp.save_credentials", KEY)).containsEntry("type", "credentials_saved")
                .containsEntry("saved_keys", List.of("KEY")).doesNotContainValue(SECRET);
        assertThat(fixture.packaged.servers(fixture.paths, List.of("amap"))).isEmpty();

        // When
        Map<String, Object> answer = fixture.ok("mcp.connect", AMAP);

        // Then
        assertThat(answer).containsEntry("type", "connected").containsEntry("applied", true);
        assertThat(McpPackageFixture.map(answer.get("item"))).containsEntry("name", "amap")
                .containsEntry("transport", "stdio").containsEntry("installed_skills", List.of("guide"));
        assertThat(answer.toString()).doesNotContain(SECRET);

        McpServerSpec spec = fixture.server("amap");
        assertThat(spec.command()).isEqualTo("npx");
        assertThat(spec.env()).isEqualTo(Map.of("KEY", SECRET));
        assertThat(spec.cwd()).isEqualTo(
                fixture.paths.mcpDirectory().resolve("mcp_hub/amap").toRealPath().toString());
        verify(fixture.connections).connect("", spec);

        JsonNode record = fixture.record("amap");
        assertThat(record.fieldNames()).toIterable().containsExactlyInAnyOrder("args", "command", "cwd", "enabled",
                "env", "integration_type", "server_id_scope", "skills", "state", "timeout_s", "transport");
        assertThat(record.path("env").path("KEY").asText()).isEqualTo("${KEY}");
        assertThat(record.path("integration_type").asText()).isEqualTo("stdio-mcp");
        assertThat(record.path("server_id_scope").asText()).isEqualTo("mcp:amap");
        assertThat(record.path("state").asText()).isEqualTo("connected");
        assertThat(record.path("enabled").asBoolean(true)).isFalse();
        assertThat(record.path("skills").toString()).isEqualTo("[\"guide\"]");

        Path skill = fixture.skills("amap").resolve("guide");
        assertThat(fixture.packaged.skillDirectories(fixture.paths)).containsExactly(fixture.skills("amap"));
        assertThat(skill.resolve("run.js")).exists();
        assertThat(Files.readString(skill.resolve("SKILL.md"))).isEqualTo("run " + skill
                + "/run.js. See @skills/connector-amap2 and " + skill + ".");
    }

    @Test
    void connect_serverUnreachable_rollsBackAndKeepsTheToken() throws IOException {
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        doThrow(new McpConnectException("MCP_UNREACHABLE", "Cannot reach the server", Map.of(), null))
                .when(fixture.connections).connect(any(), any());

        HandlerResult result = fixture.call("mcp.connect", AMAP);

        assertThat(result.getCode()).isEqualTo("MCP_UNREACHABLE");
        assertThat(result.getDetails()).containsEntry("type", "connect_failed").containsEntry("name", "amap");
        assertThat(fixture.record("amap").isMissingNode()).isTrue();
        assertThat(fixture.skills("amap")).doesNotExist();
        assertThat(new McpCredentialStore(fixture.paths.mcpDirectory()).load("amap")).containsEntry("KEY", SECRET);
    }

    @Test
    void connect_tokenRejected_asksForItAgain() throws IOException {
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        doThrow(new McpConnectException("MCP_AUTH_REJECTED", "rejected", Map.of(), null))
                .when(fixture.connections).connect(any(), any());

        assertThat(fixture.call("mcp.connect", AMAP).getCode()).isEqualTo("MCP_AUTH_REJECTED");
        assertThat(fixture.ok("mcp.connect", AMAP)).containsEntry("type", "credentials_required");
    }

    @Test
    void connect_unexpectedFailure_leavesNoConnectingRecord() throws IOException {
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        doThrow(new IllegalStateException(SECRET)).when(fixture.connections).connect(any(), any());

        HandlerResult result = fixture.call("mcp.connect", AMAP);

        assertThat(result.getCode()).isEqualTo("MCP_INTERNAL");
        assertThat(result.getMessage()).doesNotContain(SECRET);
        assertThat(fixture.record("amap").isMissingNode()).isTrue();
    }

    @Test
    void cancel_runningConnect_answersBothAndLeavesNothing() throws Exception {
        // Given
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            assertThat(fixture.record("amap").path("state").asText()).isEqualTo("connecting");
            entered.countDown();
            release.await();
            return List.of();
        }).when(fixture.connections).connect(any(), any());
        FutureTask<HandlerResult> connect = fixture.start("mcp.connect", AMAP);
        entered.await();

        // When
        Map<String, Object> cancel = fixture.ok("mcp.cancel_connect", AMAP);
        release.countDown();

        // Then
        assertThat(cancel).isEqualTo(Map.of("type", "cancelled", "name", "amap"));
        assertThat(connect.get().getResult()).isEqualTo(cancel);
        assertThat(fixture.record("amap").isMissingNode()).isTrue();
        assertThat(fixture.skills("amap")).doesNotExist();
        verify(fixture.connections).disconnect("", "amap");
    }

    @Test
    void cancel_connectedPackage_keepsIt() throws IOException {
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        fixture.ok("mcp.connect", AMAP);

        assertThat(fixture.ok("mcp.cancel_connect", AMAP)).containsEntry("type", "cancelled");

        assertThat(fixture.record("amap").path("state").asText()).isEqualTo("connected");
    }

    @Test
    void disconnect_connectedPackage_removesEverythingAndMasksTheAnswer() throws IOException {
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        fixture.ok("mcp.connect", AMAP);

        Map<String, Object> answer = fixture.ok("mcp.disconnect", AMAP);

        assertThat(answer).containsEntry("type", "disconnected").containsEntry("applied", true);
        assertThat(McpPackageFixture.map(answer.get("item"))).containsEntry("name", "amap")
                .containsEntry("server_id_scope", "mcp:amap").containsEntry("state", "connected");
        verify(fixture.connections).disconnect("", "amap");
        assertThat(fixture.packaged.servers(fixture.paths, List.of("amap"))).isEmpty();
        assertThat(fixture.packaged.skillDirectories(fixture.paths)).isEmpty();
        assertThat(fixture.skills("amap")).doesNotExist();
        assertThat(fixture.ok("mcp.connect", AMAP)).containsEntry("type", "credentials_required");
        assertThat(McpPackageFixture.map(fixture.ok("mcp.disconnect", AMAP).get("item")))
                .isEqualTo(Map.of("name", "amap", "removed", false));
    }

    @Test
    void connect_skillsOnly_asksForTokensThenConnectsWithoutServer() throws IOException {
        // Given: the declared directory is itself the skill, so it is named like the package.
        McpPackageFixture.write(fixture.paths, "mcp_local", "trip", "\"integration\":{\"type\":\"skill-only\"},"
                + "\"credentials\":{\"type\":\"token\",\"file\":\"t.json\"},\"skills\":[{\"dir\":\"s\"}]",
                "t.json", McpPackageFixture.TOKEN_SCHEMA, "s/SKILL.md", "x");
        assertThat(fixture.ok("mcp.connect", Map.of("name", "trip"))).containsEntry("type", "credentials_required")
                .containsEntry("required_tokens", List.of("KEY"));
        fixture.ok("mcp.save_credentials", Map.of("name", "trip", "tokens", Map.of("KEY", SECRET)));

        // When
        Map<String, Object> answer = fixture.ok("mcp.connect", Map.of("name", "trip"));

        // Then
        assertThat(McpPackageFixture.map(answer.get("item"))).containsEntry("installed_skills", List.of("trip"))
                .containsEntry("mcp_entry", null);
        assertThat(fixture.record("trip").fieldNames()).toIterable().containsExactlyInAnyOrder("enabled",
                "integration_type", "server_id_scope", "skills", "state");
        assertThat(fixture.packaged.servers(fixture.paths, List.of("trip"))).isEmpty();
        assertThat(fixture.skills("trip").resolve("trip/SKILL.md")).exists();
        verify(fixture.connections, never()).connect(any(), any());
    }

    @Test
    void connect_skillsCannotBeCopied_isNotConnected() throws IOException {
        Path root = McpPackageFixture.write(fixture.paths, "mcp_hub", "trip",
                "\"integration\":{\"type\":\"skill-only\"},\"skills\":[{\"dir\":\"s\"}]", "s/SKILL.md", "x");
        try {
            Files.createSymbolicLink(root.resolve("s/secrets"), dataRoot);
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available: " + unsupported.getMessage());
            return;
        }

        assertThat(fixture.call("mcp.connect", Map.of("name", "trip")).getCode()).isEqualTo("MCP_INTERNAL");

        assertThat(fixture.record("trip").isMissingNode()).isTrue();
        assertThat(fixture.packaged.skillDirectories(fixture.paths)).isEmpty();
    }

    @Test
    void connect_remoteWithoutCredentials_usesEnvironmentOnlyForPersonal() throws IOException {
        String server = "{\"type\":\"streamableHttp\",\"url\":\"https://h/mcp\",\"headers\":{\"X\":\"${V}\"}}";
        fixture.remotePackage(fixture.paths, "web", "", server);
        fixture.remotePackage(fixture.tenant, "web", "", server);
        fixture.environment.put("V", "operator");

        assertThat(fixture.ok("mcp.connect", Map.of("name", "web"))).containsEntry("type", "connected");
        assertThat(fixture.server("web").headers()).isEqualTo(Map.of("X", "operator"));
        assertThat(fixture.callAsTenant("mcp.connect", Map.of("name", "web")).getResult())
                .containsEntry("type", "credentials_required").containsEntry("required_tokens", List.of("V"));
    }

    @Test
    void connect_localProgramOfTenant_isRefused() throws IOException {
        fixture.tokenPackage(fixture.tenant);
        McpPackageFixture.write(fixture.tenant, "mcp_hub", "tool",
                "\"integration\":{\"type\":\"cli\",\"file\":\"cli.json\"}", "cli.json", "{}");

        for (String method : List.of("mcp.connect", "mcp.wait_auth")) {
            for (String name : List.of("amap", "tool")) {
                HandlerResult result = fixture.callAsTenant(method, Map.of("name", name));
                assertThat(result.getCode()).isEqualTo("MCP_BAD_REQUEST");
                assertThat(result.getMessage()).contains("not available in the enterprise edition");
            }
        }
        assertThat(fixture.callAsTenant("mcp.disconnect", Map.of("name", "tool")).isSuccess()).isTrue();
        assertThat(fixture.callAsTenant("mcp.cancel_connect", Map.of("name", "tool")).isSuccess()).isTrue();
        verify(fixture.drivers, never()).open(any(), any(), any());
        verify(fixture.drivers, never()).cancel(any(), any());
    }

    @Test
    void servers_recordOfAnotherKernelForATenant_isIgnored() throws IOException {
        fixture.tokenPackage(fixture.tenant);
        new McpCredentialStore(fixture.tenant.mcpDirectory()).save("amap", Map.of("KEY", SECRET));
        Files.createDirectories(fixture.tenant.mcpDirectory().resolve("skills/amap"));
        Files.writeString(fixture.tenant.mcpDirectory().resolve("state.json"),
                "{\"mcp\":{\"amap\":{\"state\":\"connected\",\"command\":\"npx\"}}}");

        assertThat(fixture.packaged.servers(fixture.tenant, List.of("amap"))).isEmpty();
        assertThat(fixture.packaged.skillDirectories(fixture.tenant)).isEmpty();
    }

    @Test
    void oauth_loginThenRenewal_givesEveryTurnTheCurrentToken() throws Exception {
        // Given: a static header of the package must not replace that of the login.
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\",\"headers\":"
                + "{\"authorization\":\"static\",\"X\":\"${OAUTH_ACCESS_TOKEN}\"}}");
        Map<String, Object> name = Map.of("name", "canvas");
        when(fixture.oauth.accessToken(any(), any())).thenReturn(Optional.empty());
        Map<String, Object> expected = new HashMap<>(Map.of("type", "auth_required", "name", "canvas",
                "integration_type", "remote-mcp", "auth_required", true, "auth_pending", true, "host_oauth", true,
                "step_index", 0, "steps_total", 1, "credential_kind", "oauth"));
        expected.put("auth_url", null);
        assertThat(fixture.ok("mcp.connect", name)).isEqualTo(expected);
        assertThat(fixture.record("canvas").isMissingNode()).isTrue();

        // When: the callback arrives while the WebUI waits.
        CountDownLatch waiting = new CountDownLatch(3);
        when(fixture.oauth.accessToken(any(), any())).thenAnswer(call -> {
            waiting.countDown();
            return waiting.getCount() > 0 ? Optional.empty() : Optional.of("first");
        });
        Map<String, Object> answer = fixture.ok("mcp.wait_auth", Map.of("name", "canvas", "step_index", 0));

        // Then
        assertThat(answer).containsEntry("type", "connected");
        assertThat(answer.toString()).doesNotContain("first");
        assertThat(fixture.record("canvas").at("/headers/Authorization").asText())
                .isEqualTo("Bearer ${OAUTH_ACCESS_TOKEN}");
        McpServerSpec before = fixture.server("canvas");
        assertThat(before.headers()).isEqualTo(Map.of("Authorization", "Bearer first", "X", "first"));
        when(fixture.oauth.accessToken(any(), any())).thenReturn(Optional.of("second"));
        assertThat(fixture.server("canvas")).isNotEqualTo(before)
                .satisfies(spec -> assertThat(spec.headers()).containsEntry("Authorization", "Bearer second"));
        when(fixture.oauth.accessToken(any(), any())).thenReturn(Optional.empty());
        assertThat(fixture.packaged.servers(fixture.paths, List.of("canvas"))).isEmpty();
    }

    @Test
    void oauth_refusedToken_isRenewedOnce() throws IOException {
        // Given: the server accepts the renewed token only.
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\"}");
        renewTo(Optional.of("new"));
        acceptOnly("Bearer new");

        // When, then
        assertThat(fixture.ok("mcp.connect", Map.of("name", "canvas"))).containsEntry("type", "connected");
        verify(fixture.oauth).rejected(any(), any());
        verify(fixture.oauth, never()).forget(any(), any());
    }

    @Test
    void oauth_noTokenIsAccepted_endsTheLoginOnlyWhenTheNewOneIsRefused() throws IOException {
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\"}");
        acceptOnly("none");

        renewTo(Optional.empty());
        assertThat(fixture.call("mcp.connect", Map.of("name", "canvas")).getCode()).isEqualTo("MCP_AUTH_REJECTED");
        // Perhaps the provider cannot be reached now. The next connect asks for a login.
        verify(fixture.oauth, never()).forget(any(), any());
        assertThat(fixture.ok("mcp.connect", Map.of("name", "canvas"))).containsEntry("type", "auth_required");

        renewTo(Optional.of("new"));
        assertThat(fixture.call("mcp.connect", Map.of("name", "canvas")).getCode()).isEqualTo("MCP_AUTH_REJECTED");
        verify(fixture.oauth).forget(any(), any());
        assertThat(fixture.record("canvas").isMissingNode()).isTrue();
    }

    @Test
    void acquire_refusedTokenInATurn_isRenewedOnce() throws IOException {
        // Given: a turn with another server resolved its servers with a token the server no longer accepts.
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\"}");
        renewTo(Optional.of("new"));
        fixture.ok("mcp.connect", Map.of("name", "canvas"));
        McpServerSpec other = new McpServerSpec("own", "sse", "", List.of(), Map.of(), "https://o", Map.of(), null);
        List<McpServerSpec> turn = List.of(other, fixture.server("canvas"));
        acceptOnly("Bearer new");
        McpLease lease = McpLease.none();
        when(fixture.connections.acquire(eq(""), any())).thenThrow(new McpUnavailableException(List.of("canvas")))
                .thenReturn(lease);

        // When
        assertThat(fixture.packaged.acquire("", turn)).isSameAs(lease);

        // Then
        verify(fixture.connections).acquire("", List.of(other, fixture.server("canvas")));
        assertThat(fixture.server("canvas").headers()).containsEntry("Authorization", "Bearer new");
    }

    @Test
    void acquire_otherFailure_isReportedWithoutASecondAttempt() {
        McpServerSpec own = new McpServerSpec("own", "sse", "", List.of(), Map.of(), "https://o", Map.of(), null);
        when(fixture.connections.acquire(any(), any())).thenThrow(new McpUnavailableException(List.of("own")));

        assertThatThrownBy(() -> fixture.packaged.acquire("", List.of(own)))
                .isInstanceOf(McpUnavailableException.class);
        verify(fixture.connections, never()).connect(any(), any());
    }

    @Test
    void oauth_loginCannotBeDeleted_isAPartialFailure() throws IOException {
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\"}");
        doThrow(new McpStorageException("disk", null)).when(fixture.oauth).forget(any(), any());
        assertThat(fixture.ok("mcp.disconnect", Map.of("name", "canvas"))).containsEntry("applied", false)
                .containsKey("error");
    }

    @Test
    void oauth_cancelWhileWaiting_endsTheWait() throws Exception {
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\"}");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(fixture.oauth.accessToken(any(), any())).thenAnswer(call -> {
            entered.countDown();
            release.await();
            return Optional.empty();
        });
        FutureTask<HandlerResult> wait = fixture.start("mcp.wait_auth", Map.of("name", "canvas"));
        entered.await();

        fixture.ok("mcp.cancel_connect", Map.of("name", "canvas"));
        release.countDown();

        assertThat(wait.get().getResult()).containsEntry("type", "cancelled");
        // The login page may still be open.
        verify(fixture.oauth).withdraw(any(), any());
    }

    @Test
    void oauth_waitEndsByTheClock() throws IOException {
        fixture.remotePackage(fixture.paths, "canvas", LOGIN, "{\"url\":\"https://h/mcp\"}");
        when(fixture.oauth.accessToken(any(), any())).thenAnswer(call -> {
            fixture.time.addAndGet(Duration.ofMinutes(4).toNanos());
            return Optional.empty();
        });

        assertThat(fixture.call("mcp.wait_auth", Map.of("name", "canvas")).getCode()).isEqualTo("MCP_AUTH_FAILED");

        verify(fixture.oauth, times(3)).accessToken(any(), any());
    }

    @Test
    void install_whileTheFirstOneConnects_joinsIt() throws Exception {
        // Given
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        when(fixture.market.answer(any(), any(), any())).thenReturn(HandlerResult.ok(
                Map.of("type", "installed", "item", Map.of("id", "a1", "name", "amap", "installed", true))));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            release.await();
            return List.of();
        }).when(fixture.connections).connect(any(), any());
        FutureTask<HandlerResult> first = fixture.start("mcp.install", Map.of("id", "a1"));
        entered.await();

        // When: the second one waits for the answer of the first.
        AtomicReference<Thread> caller = new AtomicReference<>();
        FutureTask<HandlerResult> second = startSecondInstall(caller);
        await().until(() -> caller.get() != null && caller.get().getState() == Thread.State.WAITING);
        release.countDown();

        // Then: only the first one closed the connection of an older version, before its own connect.
        for (FutureTask<HandlerResult> install : List.of(first, second)) {
            assertThat(McpPackageFixture.map(install.get().getResult().get("connect")))
                    .containsEntry("type", "connected");
        }
        verify(fixture.connections).disconnect("", "amap");
        verify(fixture.connections).connect(any(), any());
    }

    private FutureTask<HandlerResult> startSecondInstall(AtomicReference<Thread> caller) {
        return McpPackageFixture.startThread("test-second-install", () -> {
            caller.set(Thread.currentThread());
            return fixture.call("mcp.install", Map.of("id", "a1"));
        });
    }

    @Test
    void firstRequest_packageLeftConnecting_isSettled() throws IOException {
        fixture.tokenPackage(fixture.paths);
        Files.createDirectories(fixture.skills("amap"));
        Files.writeString(fixture.paths.mcpDirectory().resolve("state.json"),
                "{\"mcp\":{\"amap\":{\"state\":\"connecting\",\"command\":\"npx\"}}}");

        fixture.call("mcp.list", Map.of());

        assertThat(fixture.record("amap").isMissingNode()).isTrue();
        assertThat(fixture.skills("amap")).doesNotExist();
    }

    @Test
    void install_answerContainsTheOutcomeOfTheConnect() throws IOException {
        fixture.tokenPackage(fixture.paths);
        when(fixture.market.answer(any(), any(), any())).thenReturn(HandlerResult.ok(
                Map.of("type", "installed", "item", Map.of("id", "a1", "name", "amap", "installed", true))));
        assertThat(McpPackageFixture.map(fixture.ok("mcp.install", Map.of("id", "a1")).get("connect")))
                .containsEntry("type", "credentials_required");

        fixture.ok("mcp.save_credentials", KEY);
        doThrow(new McpConnectException("MCP_HTTP_ERROR", "Server returned HTTP 500", Map.of("status", "500"), null))
                .when(fixture.connections).connect(any(), any());

        Map<String, Object> answer = fixture.ok("mcp.install", Map.of("id", "a1"));

        assertThat(answer).containsEntry("type", "installed");
        assertThat(McpPackageFixture.map(answer.get("connect"))).isEqualTo(Map.of("type", "connect_failed", "name",
                "amap", "code", "MCP_HTTP_ERROR", "error", "Server returned HTTP 500", "status", "500"));
    }

    @Test
    void show_connectedPackage_opensTheConnectionForTheTools() throws IOException {
        fixture.tokenPackage(fixture.paths);
        fixture.ok("mcp.save_credentials", KEY);
        fixture.ok("mcp.connect", AMAP);
        when(fixture.market.answer(any(), any(), any())).thenReturn(HandlerResult.ok(Map.of("type", "detail", "item",
                Map.of("name", "amap", "source", "hub", "connection_state", "connected", "tools", List.of()))));
        when(fixture.connections.connect(eq(""), any())).thenReturn(List.of(new McpToolInfo("search", "Searches")));

        Map<String, Object> item = McpPackageFixture.map(fixture.ok("mcp.show", Map.of("id", "amap")).get("item"));

        assertThat(item).containsEntry("tools", List.of(Map.of("name", "search", "description", "Searches")));
    }

    @Test
    void uninstall_byAssetId_endsThePackageThenRemovesIt() throws IOException {
        // Given
        fixture.tokenPackage(fixture.paths);
        Files.writeString(fixture.paths.mcpDirectory().resolve("hub_state.json"), """
                {"packages":[{"asset_id":"a1","kind":"mcp","package_id":"amap","version":"1","checksum_sha256":"",
                "installed_at":""}]}""");
        fixture.ok("mcp.save_credentials", KEY);
        fixture.ok("mcp.connect", AMAP);

        // When
        Map<String, Object> answer = fixture.ok("mcp.uninstall", Map.of("id", "a1"));

        // Then
        assertThat(answer).isEqualTo(Map.of("type", "uninstalled", "applied", true, "results",
                List.of(Map.of("id", "a1", "package_name", "amap", "source", "hub", "ok", true))));
        verify(fixture.market).remove(eq(fixture.paths), any());
        assertThat(fixture.record("amap").isMissingNode()).isTrue();
        assertThat(new McpCredentialStore(fixture.paths.mcpDirectory()).load("amap")).isEmpty();
    }

    @Test
    void uninstall_builtinPackage_isRefused() throws IOException {
        McpPackageFixture.write(fixture.paths, "mcp_builtins", "own", "\"integration\":{\"type\":\"skill-only\"}");

        assertThat(fixture.ok("mcp.uninstall", Map.of("id", "own")).toString())
                .contains("MCP_BUILTIN_NOT_REMOVABLE", "builtin connector cannot be removed");
        verify(fixture.market, never()).remove(any(), any());
    }

    @Test
    void deleteCustom_uploadedPackage_removesIt() throws IOException {
        McpPackageFixture.write(fixture.paths, "mcp_local", "mine", "\"integration\":{\"type\":\"skill-only\"}");

        Map<String, Object> answer = fixture.ok("mcp.delete_custom", Map.of("name", "mine"));

        assertThat(answer).containsEntry("type", "deleted").containsEntry("applied", true).containsEntry("item",
                Map.of("name", "mine", "removed", true, "was_connected", false));
        verify(fixture.market).remove(eq(fixture.paths), any());
    }

    @Test
    void waitAuth_wrongParameters_failAtOnce() throws IOException {
        fixture.tokenPackage(fixture.paths);

        assertThat(fixture.call("mcp.wait_auth", Map.of("step_index", 0)).getMessage())
                .isEqualTo("mcp name is required");
        HandlerResult step = fixture.call("mcp.wait_auth", Map.of("name", "feishu", "step_index", "abc"));
        assertThat(step.getCode()).isEqualTo("MCP_BAD_REQUEST");
        assertThat(step.getMessage()).isEqualTo("invalid literal for int() with base 10: 'abc'");
        assertThat(fixture.call("mcp.wait_auth", Map.of("name", "feishu")).getCode()).isEqualTo("MCP_NOT_FOUND");
        assertThat(fixture.call("mcp.wait_auth", AMAP).getCode()).isEqualTo("MCP_BAD_REQUEST");
    }

    @Test
    void oauthStart_unknownPackage_isLeftToTheLogin() {
        when(fixture.oauth.start(any(), eq(null), any())).thenReturn(HandlerResult.fail("MCP_AUTH_FAILED", "x"));

        assertThat(fixture.call("mcp.oauth.start", Map.of("name", "none")).getCode()).isEqualTo("MCP_AUTH_FAILED");
    }

    /**
     * The login gives {@code old} until that is refused, then the given token.
     *
     * @param next token after the refusal, or empty when the login cannot renew it
     */
    private void renewTo(Optional<String> next) {
        AtomicReference<Optional<String>> current = new AtomicReference<>(Optional.of("old"));
        when(fixture.oauth.accessToken(any(), any())).thenAnswer(call -> current.get());
        doAnswer(call -> {
            current.set(next);
            return null;
        }).when(fixture.oauth).rejected(any(), any());
    }

    private void acceptOnly(String authorization) {
        doAnswer(call -> {
            McpServerSpec spec = call.getArgument(1);
            if (!authorization.equals(spec.headers().get("Authorization"))) {
                throw new McpConnectException("MCP_AUTH_REJECTED", "rejected", Map.of(), null);
            }
            return List.of();
        }).when(fixture.connections).connect(any(), any());
    }

    @Test
    void catalog_selectedPackage_isNotLoggedAsUnknown() throws IOException {
        fixture.tokenPackage(fixture.paths);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        assertThat(LoggerFactory.getLogger(McpServerCatalog.class)).isInstanceOfSatisfying(Logger.class, logger -> {
            logger.addAppender(logs);
            try {
                new McpServerCatalog(fixture.paths, name -> null).resolve(List.of("amap", "nobody"));
            } finally {
                logger.detachAppender(logs);
            }
        });

        assertThat(logs.list).singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage()).contains("nobody"));
    }
}
