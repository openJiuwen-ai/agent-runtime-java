/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.e2a.bridge.HandlerResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Covers the flow around a command line program: installation, login in several steps, waiting and cancelling.
 *
 * @since 2026-12-28
 */
@Timeout(30)
class McpPackageProgramsTest {

    private static final Map<String, Object> NAME = Map.of("name", "lark");
    private static final Map<String, Object> VERSIONS = Map.of("version", "1.0.0", "min_version", "1.0.0",
            "version_ok", true);
    private static final McpCliDriver.Status LOGGED_IN = new McpCliDriver.Status(true, List.of());
    private static final McpCliDriver.Status LOGGED_OUT = new McpCliDriver.Status(false, List.of("identity"));
    private static final McpCliDriver.AuthStep DONE = new McpCliDriver.AuthStep(true, "", false, "");

    @TempDir
    private Path dataRoot;
    private McpPackageFixture fixture;

    @BeforeEach
    void setUp() throws IOException {
        fixture = new McpPackageFixture(dataRoot);
        writePackage("");
        when(fixture.drivers.open(any(), any(), any())).thenReturn(fixture.driver);
        when(fixture.driver.install(any())).thenReturn(new McpCliDriver.Install(true, "", "", VERSIONS));
        when(fixture.driver.authSteps()).thenReturn(2);
        when(fixture.driver.status()).thenReturn(LOGGED_OUT);
        when(fixture.driver.hasStatusCommand()).thenReturn(true);
        when(fixture.driver.authFields(anyInt())).thenAnswer(call -> Map.of("auth_domain", "accounts.example",
                "command", "login " + call.getArgument(0)));
    }

    @Test
    void connect_firstStepIsDone_asksForTheSecondWithoutARecord() throws IOException {
        when(fixture.driver.authStep(0)).thenReturn(DONE);
        when(fixture.driver.authStep(1)).thenReturn(waiting("https://accounts.example/x"));

        Map<String, Object> answer = fixture.ok("mcp.connect", NAME);

        assertThat(answer).isEqualTo(Map.ofEntries(Map.entry("type", "auth_required"), Map.entry("name", "lark"),
                Map.entry("integration_type", "cli"), Map.entry("auth_required", true), Map.entry("step_index", 1),
                Map.entry("steps_total", 2), Map.entry("auth_url", "https://accounts.example/x"),
                Map.entry("auth_domain", "accounts.example"), Map.entry("command", "login 1"),
                Map.entry("install", VERSIONS)));
        assertThat(fixture.record("lark").isMissingNode()).isTrue();
    }

    @Test
    void connect_alreadyLoggedIn_connectsWithTheSkills() throws IOException {
        when(fixture.driver.status()).thenReturn(LOGGED_IN);

        Map<String, Object> answer = fixture.ok("mcp.connect", NAME);

        assertThat(answer).containsEntry("type", "connected");
        assertThat(McpPackageFixture.map(answer.get("item"))).containsEntry("installed_skills", List.of("docs"))
                .containsEntry("auth_required", false).containsEntry("install", VERSIONS);
        assertThat(fixture.record("lark").path("integration_type").asText()).isEqualTo("cli");
        assertThat(fixture.record("lark").path("state").asText()).isEqualTo("connected");
        assertThat(fixture.packaged.skillDirectories(fixture.paths)).containsExactly(fixture.skills("lark"));
        assertThat(fixture.packaged.servers(fixture.paths, List.of("lark"))).isEmpty();
        verify(fixture.driver, never()).authStep(anyInt());
    }

    @Test
    void connect_programNotUsable_namesRuntimeAndCommand() {
        when(fixture.driver.install(any())).thenReturn(new McpCliDriver.Install(false, "MCP_RUNTIME_MISSING", "no node",
                Map.of("runtime", "node", "install_cmd", "npm i")));

        HandlerResult result = fixture.call("mcp.connect", NAME);

        assertThat(result.getCode()).isEqualTo("MCP_RUNTIME_MISSING");
        assertThat(result.getMessage()).isEqualTo("no node");
        assertThat(result.getDetails()).isEqualTo(Map.of("type", "connect_failed", "name", "lark", "runtime", "node",
                "install_cmd", "npm i"));
    }

    @Test
    void connect_stepFails_reportsItsText() {
        when(fixture.driver.authStep(0)).thenReturn(new McpCliDriver.AuthStep(false, "", false, "step failed"));
        assertThat(fixture.call("mcp.connect", NAME).getCode()).isEqualTo("MCP_BAD_REQUEST");

        when(fixture.driver.authStep(0)).thenReturn(
                new McpCliDriver.AuthStep(false, "", false, "step failed (CLI binary missing): x"));
        assertThat(fixture.call("mcp.connect", NAME).getCode()).isEqualTo("MCP_CLI_INCOMPLETE");
    }

    @Test
    void connect_tokenIsTheOnlyLogin_asksForItAndForgetsARejectedOne() throws IOException {
        // Given
        writePackage("\"credentials\":{\"type\":\"token\",\"file\":\"t.json\"},");
        when(fixture.driver.authSteps()).thenReturn(0);
        assertThat(fixture.ok("mcp.connect", NAME)).containsEntry("type", "credentials_required")
                .containsEntry("integration_type", "cli").containsEntry("required_tokens", List.of("KEY"));
        verify(fixture.driver, never()).install(any());
        fixture.ok("mcp.save_credentials", Map.of("name", "lark", "tokens", Map.of("KEY", "wrong")));

        // When, then
        assertThat(fixture.call("mcp.connect", NAME).getCode()).isEqualTo("MCP_CREDENTIALS_INVALID");
        assertThat(fixture.ok("mcp.connect", NAME)).containsEntry("type", "credentials_required");
    }

    @Test
    void waitAuth_stepEnds_answersTheNextOneAndThenConnected() {
        // Given: the first command runs for a while, then ends without a login.
        when(fixture.driver.isAuthDone()).thenReturn(false, false, true);
        when(fixture.driver.authStep(1)).thenReturn(waiting("https://accounts.example/2"));

        // When, then: only the WebUI can open the address of the second step.
        assertThat(fixture.ok("mcp.wait_auth", Map.of("name", "lark", "step_index", 0)))
                .containsEntry("type", "auth_required").containsEntry("step_index", 1)
                .containsEntry("auth_url", "https://accounts.example/2");

        when(fixture.driver.isAuthDone()).thenReturn(false);
        when(fixture.driver.status()).thenReturn(LOGGED_OUT, LOGGED_OUT, LOGGED_IN);
        assertThat(fixture.ok("mcp.wait_auth", Map.of("name", "lark", "step_index", 1)))
                .containsEntry("type", "connected");
    }

    @Test
    void waitAuth_userNeverLogsIn_timesOutWithoutARecord() throws IOException {
        // Given: a question can take minutes, so the number of questions says nothing about the time.
        when(fixture.driver.status()).thenAnswer(call -> {
            fixture.time.addAndGet(Duration.ofMinutes(2).toNanos());
            return LOGGED_OUT;
        });

        // When
        HandlerResult result = fixture.call("mcp.wait_auth", Map.of("name", "lark", "step_index", 1));

        // Then
        verify(fixture.driver, times(6)).status();
        assertThat(result.getCode()).isEqualTo("MCP_AUTH_FAILED");
        assertThat(result.getDetails()).containsEntry("type", "connect_failed");
        assertThat(fixture.record("lark").isMissingNode()).isTrue();
    }

    @Test
    void waitAuth_anotherOneWaits_isRefusedWithoutHoldingTheThread() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(fixture.driver.status()).thenAnswer(call -> {
            entered.countDown();
            release.await();
            return LOGGED_IN;
        });
        FutureTask<HandlerResult> first = fixture.start("mcp.wait_auth", NAME);
        entered.await();

        HandlerResult second = fixture.call("mcp.wait_auth", NAME);
        release.countDown();

        assertThat(second.getCode()).isEqualTo("MCP_AUTH_FAILED");
        assertThat(second.getDetails()).containsEntry("type", "connect_failed");
        assertThat(first.get().getResult()).containsEntry("type", "connected");
    }

    @Test
    void cancel_whileWaiting_endsWaitAndProgram() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(fixture.driver.status()).thenAnswer(call -> {
            entered.countDown();
            release.await();
            return LOGGED_OUT;
        });
        FutureTask<HandlerResult> wait = fixture.start("mcp.wait_auth", NAME);
        entered.await();

        assertThat(fixture.ok("mcp.cancel_connect", NAME)).containsEntry("type", "cancelled");
        release.countDown();

        assertThat(wait.get().getResult()).isEqualTo(Map.of("type", "cancelled", "name", "lark"));
        verify(fixture.drivers).cancel(fixture.paths.mcpDirectory(), "lark");
    }

    @Test
    void connect_whileAnOldWaitRuns_startsAgain() throws Exception {
        // Given: the user closed the page that waits. Its question to the program lasts longer than the new connect.
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean isFirst = new AtomicBoolean(true);
        when(fixture.driver.authStep(0)).thenReturn(waiting(""));
        when(fixture.driver.status()).thenAnswer(call -> {
            if (isFirst.getAndSet(false)) {
                entered.countDown();
                release.await();
            }
            return LOGGED_OUT;
        });
        FutureTask<HandlerResult> wait = fixture.start("mcp.wait_auth", NAME);
        entered.await();

        // When
        Map<String, Object> connect = fixture.ok("mcp.connect", NAME);
        release.countDown();

        // Then
        assertThat(connect).containsEntry("type", "auth_required").containsEntry("auth_url", null);
        assertThat(wait.get().getResult()).containsEntry("type", "cancelled");
        // The program that waits now belongs to the new connect.
        verify(fixture.drivers, never()).cancel(any(), any());
    }

    @Test
    void cancel_duringALoginStep_endsTheProgramThatStartedMeanwhile() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(fixture.driver.authStep(0)).thenAnswer(call -> {
            entered.countDown();
            release.await();
            return waiting("https://accounts.example/x");
        });
        FutureTask<HandlerResult> connect = fixture.start("mcp.connect", NAME);
        entered.await();
        fixture.ok("mcp.cancel_connect", NAME);
        release.countDown();

        assertThat(connect.get().getResult()).containsEntry("type", "cancelled");
        verify(fixture.drivers, times(2)).cancel(fixture.paths.mcpDirectory(), "lark");
    }

    @Test
    void disconnect_logsTheProgramOut() throws IOException {
        when(fixture.driver.status()).thenReturn(LOGGED_IN);
        fixture.ok("mcp.connect", NAME);

        assertThat(fixture.ok("mcp.disconnect", NAME)).containsEntry("type", "disconnected");

        verify(fixture.driver).unauth();
        verify(fixture.drivers).cancel(fixture.paths.mcpDirectory(), "lark");
        assertThat(fixture.record("lark").isMissingNode()).isTrue();
    }

    private static McpCliDriver.AuthStep waiting(String url) {
        return new McpCliDriver.AuthStep(true, url, true, "");
    }

    private void writePackage(String credentials) throws IOException {
        McpPackageFixture.write(fixture.paths, "mcp_hub", "lark", credentials
                + "\"integration\":{\"type\":\"cli\",\"file\":\"cli.json\"},\"skills\":[{\"dir\":\"skills\"}]",
                "cli.json", "{}", "t.json", McpPackageFixture.TOKEN_SCHEMA, "skills/docs/SKILL.md", "x");
    }
}
