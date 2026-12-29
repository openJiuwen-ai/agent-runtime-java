/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.server.mcp.McpCliDriver.AuthStep;
import com.openjiuwen.service.server.mcp.McpCliDriver.Install;
import com.openjiuwen.service.server.mcp.McpCliDriver.Limits;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Covers installation, login, state and logout of connector programs with small scripts in place of the programs.
 *
 * @since 2026-12-28
 */
@DisabledOnOs(OS.WINDOWS)
class McpCliDriverTest {
    private static final Logger log = LoggerFactory.getLogger(McpCliDriverTest.class);
    private static final Duration LONG = Duration.ofSeconds(30);
    private static final Limits LIMITS = new Limits(LONG, LONG, LONG, LONG);
    private static final String LOGIN = "echo $$ > login.pid; sleep 60 & echo $! > child.pid; ";

    @TempDir
    private Path directory;
    private Path bin;
    private Path mcp;
    private final Map<String, Object> file = new LinkedHashMap<>();
    private final ThreadPoolExecutor installer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), task -> {
        Thread thread = new Thread(task, "test-install");
        thread.setUncaughtExceptionHandler((failed, error) -> log.error("Thread {} failed", failed.getName(), error));
        return thread;
    });

    @BeforeEach
    void createDirectories() throws IOException {
        bin = Files.createDirectory(directory.resolve("bin"));
        mcp = directory.resolve("mcp");
        file.put("runtime", Map.of("type", "node"));
        file.put("versionCheck", Map.of("command", "tool --version", "minVersion", "1.0.79"));
        file.put("init", "setup tool@{version}");
    }

    @AfterEach
    void endLogins() {
        McpCliDriver.cancel(mcp, "demo");
        McpCliDriver.cancel(directory.resolve("other"), "demo");
        installer.shutdown();
    }

    @Test
    void install_pinnedVersionIsThere_doesNotRunTheInstallation() throws IOException {
        program("tool", "echo 'tool 1.0.79 build 123'");
        program("setup", "touch installed");

        Install result = driver().install(() -> true);

        assertThat(result).isEqualTo(new Install(true, "", "",
                Map.of("version", "1.0.79", "min_version", "1.0.79", "version_ok", true)));
        assertThat(directory.resolve("installed")).doesNotExist();
    }

    @Test
    void install_newerVersionIsThere_installsThePinnedOne() throws IOException {
        program("tool", "if [ -f installed ]; then cat installed; else echo 1.0.90; fi");
        program("setup", "echo \"$1\" > installed");

        assertThat(driver().install(() -> true).isSuccess()).isTrue();
        assertThat(directory.resolve("installed")).content().isEqualTo("tool@1.0.79\n");
    }

    @Test
    void install_shorterVersionText_isTheSameVersion() throws IOException {
        file.put("versionCheck", Map.of("command", "tool --version", "minVersion", "1.2.0"));
        program("tool", "echo 1.2");

        assertThat(driver().install(() -> true).isSuccess()).isTrue();
    }

    @Test
    void install_installerMissing_namesTheRuntime() {
        Install result = driver().install(() -> true);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.code()).isEqualTo("MCP_RUNTIME_MISSING");
        assertThat(result.message()).startsWith("mcp 'demo' CLI runtime 'node' not found on PATH; init failed (rc=-1): "
                + "[Errno 2] No such file or directory: 'setup'");
        assertThat(result.details()).isEqualTo(Map.of("runtime", "node", "install_cmd", "setup tool@1.0.79"));
    }

    @Test
    void install_noNetwork_isNamedAlsoWhenTheProgramIsMissing() throws IOException {
        program("setup", "echo 'npm ERR! code ETIMEDOUT' >&2; exit 1");

        Install result = driver().install(() -> true);

        assertThat(result.code()).isEqualTo("MCP_INSTALL_NETWORK");
        assertThat(result.message())
                .startsWith("mcp 'demo' CLI install failed (network): init failed (rc=1): npm ERR!");
    }

    @Test
    void install_scriptNeedsPowershell_isNamed() throws IOException {
        program("setup", "echo 'npm ERR! spawn powershell.exe ENOENT'; exit 1");

        assertThat(driver().install(() -> true).code()).isEqualTo("MCP_INSTALL_SCRIPT_DEP");
    }

    @Test
    void install_programStillMissingOrOther_isIncomplete() throws IOException {
        program("setup", "exit 0");

        Install missing = driver().install(() -> true);
        program("tool", "echo 1.0.70");
        Install other = driver().install(() -> true);

        assertThat(missing.code()).isEqualTo("MCP_CLI_INCOMPLETE");
        assertThat(missing.message()).startsWith("mcp 'demo' CLI binary not found on PATH; could not parse version");
        assertThat(other.code()).isEqualTo("MCP_CLI_INCOMPLETE");
        assertThat(other.message())
                .isEqualTo("mcp 'demo' CLI version check failed: got '1.0.70', expected '1.0.79'; ");
    }

    @Test
    void install_failsWithoutVersionCheck_isAFailure() throws IOException {
        file.remove("versionCheck");
        program("setup", "exit 3");

        assertThat(driver().install(() -> true).isSuccess()).isFalse();

        program("setup", "exit 0");
        assertThat(driver().install(() -> true).isSuccess()).isTrue();
    }

    @Test
    void install_programsPrintCredentials_areNotShown() throws IOException {
        program("setup", "echo \"token $DEMO_TOKEN of $OTHER $SERVER_KEY\"; exit 1");
        McpCliDriver driver = new McpCliDriver(item(), mcp, Map.of("DEMO_TOKEN", "s3cr3t", "OTHER", "undeclared"),
                Map.of("PATH", path(), "SERVER_KEY", "key"), LIMITS);

        assertThat(driver.install(() -> true).message()).contains("token ****** of")
                .doesNotContain("s3cr3t", "undeclared", "key");
    }

    @Test
    void install_doesNotEnd_isEndedWithItsChildren() throws Exception {
        program("tool", LOGIN + "wait");
        file.remove("init");

        Install result = driver(new Limits(Duration.ofSeconds(3), LONG, LONG, LONG)).install(() -> true);

        assertThat(result.isSuccess()).isFalse();
        assertEnded("login.pid");
        assertEnded("child.pid");
    }

    @Test
    void cancel_installationRuns_endsItWithItsChildren() throws Exception {
        // Given
        program("tool", "echo 1.0.0");
        program("setup", LOGIN + "wait; touch installed");
        AtomicBoolean isWanted = new AtomicBoolean(true);
        Future<Install> install = installer.submit(() -> driver().install(isWanted::get));
        awaitContent("child.pid");

        // When
        isWanted.set(false);
        McpCliDriver.cancel(mcp, "demo");

        // Then
        assertThat(install.get(20, TimeUnit.SECONDS).isSuccess()).isFalse();
        assertEnded("login.pid");
        assertEnded("child.pid");
        assertThat(directory.resolve("installed")).doesNotExist();
    }

    @Test
    void install_threadInterrupted_endsTheProgramWithItsChildren() throws Exception {
        program("tool", "echo 1.0.0");
        program("setup", LOGIN + "wait; touch installed");
        CompletableFuture<Install> install = new CompletableFuture<>();
        installer.execute(() -> install.complete(driver().install(() -> true)));
        awaitContent("child.pid");

        // Interrupts the running task.
        installer.shutdownNow();

        assertThat(install.get(20, TimeUnit.SECONDS).message()).contains("init failed (rc=-1): interrupted");
        assertEnded("login.pid");
        assertEnded("child.pid");
        assertThat(directory.resolve("installed")).doesNotExist();
    }

    @Test
    void authStep_threadInterrupted_endsTheLogin() throws Exception {
        login("echo no address");
        CompletableFuture<AuthStep> step = new CompletableFuture<>();
        installer.execute(() -> step.complete(driver().authStep(0)));
        awaitContent("child.pid");

        // Interrupts the running task.
        installer.shutdownNow();

        assertThat(step.get(20, TimeUnit.SECONDS)).isEqualTo(failure("mcp 'demo' auth step 0 failed: interrupted"));
        assertEnded("login.pid");
        assertEnded("child.pid");
        assertThat(driver().isAuthDone()).isNull();
    }

    @Test
    void install_cancelledBeforeOrWhileItStarts_doesNotGoOn() throws Exception {
        program("tool", "echo 1.0.0");
        program("setup", "touch started; sleep 60");

        assertThat(driver().install(() -> false).isSuccess()).isFalse();
        assertThat(directory.resolve("started")).doesNotExist();

        // The first question comes before the start, the second after it: that program is ended at once.
        AtomicInteger questions = new AtomicInteger();
        assertThat(driver().install(() -> questions.getAndIncrement() == 0).isSuccess()).isFalse();
        assertThat(questions).hasValueGreaterThan(1);
    }

    @Test
    void install_endlessOutput_isRead() throws IOException {
        program("tool", "echo 1.0.79; i=0; while [ $i -lt 9000 ]; do echo "
                + "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx; i=$((i+1)); done");

        assertThat(driver().install(() -> true).isSuccess()).isTrue();
    }

    @Test
    void authStep_notNeeded_isSkipped() throws IOException {
        file.put("auth", List.of(Map.of("command", "tool login", "skipIf", "tool show", "authWaitForExit", true)));
        program("tool", "[ \"$1\" = show ]");

        assertThat(driver().authStep(0)).isEqualTo(new AuthStep(true, "", false, ""));
        assertThat(driver().isAuthDone()).isNull();
    }

    @Test
    void authStep_printsAddress_goesOnUntilCancelled() throws Exception {
        login("echo 'docs https://help.example/x'; "
                + "printf 'open \\033[4mhttps://login.example/a?code=1\\033[0m now\\n'");
        McpCliDriver driver = driver();

        AuthStep step = driver.authStep(0);

        assertThat(step).isEqualTo(new AuthStep(true, "https://login.example/a?code=1", true, ""));
        assertThat(driver.authFields(0)).isEqualTo(Map.of("auth_domain", "login.example", "command", "tool login"));
        assertThat(driver().isAuthDone()).isFalse();
        McpCliDriver.cancel(mcp, "demo");
        assertEnded("login.pid");
        assertEnded("child.pid");
        assertThat(driver.isAuthDone()).isNull();
    }

    @Test
    void authStep_programOpensBrowser_answersNoAddress() throws IOException {
        login("echo https://login.example/a");
        file.put("authSuppressBrowser", true);

        assertThat(driver().authStep(0)).isEqualTo(new AuthStep(true, "", true, ""));
    }

    @Test
    void authStep_endsItself_isDoneOnce() throws IOException {
        file.put("auth", Map.of("linux", "tool login"));
        file.put("authUrlDomain", "login.example");
        program("tool", "printf 'open https://login.example/last'");
        McpCliDriver driver = driver();

        assertThat(driver.authStep(0).url()).isEqualTo("https://login.example/last");
        assertThat(driver.isAuthDone()).isTrue();
        assertThat(driver.isAuthDone()).isNull();
    }

    @Test
    void authStep_silent_returnsAfterTheWait() throws IOException {
        login("");

        AuthStep step = driver(new Limits(LONG, Duration.ofMillis(300), LONG, LONG)).authStep(0);

        assertThat(step).isEqualTo(new AuthStep(true, "", true, ""));
        assertThat(driver().isAuthDone()).isFalse();
    }

    @Test
    void authStep_again_replacesTheLoginOfTheSameUserOnly() throws Exception {
        login("echo https://login.example/a");
        McpCliDriver other = new McpCliDriver(item(), directory.resolve("other"), Map.of(), Map.of("PATH", path()),
                LIMITS);
        other.authStep(0);
        ProcessHandle otherLogin = process("login.pid");
        driver().authStep(0);
        ProcessHandle first = process("login.pid");

        driver().authStep(0);

        first.onExit().get(10, TimeUnit.SECONDS);
        assertThat(process("login.pid").isAlive()).isTrue();
        assertThat(otherLogin.isAlive()).isTrue();
        assertThat(other.isAuthDone()).isFalse();
    }

    @Test
    void authStep_longestTimeOver_isEndedEvenIfItIgnoresTheSignal() throws Exception {
        file.put("auth", Map.of("linux", "tool login"));
        file.put("authUrlDomain", "login.example");
        program("tool", "trap '' TERM; echo $$ > login.pid; echo https://login.example/a; while :; do sleep 1; done");

        driver(new Limits(LONG, LONG, LONG, Duration.ofSeconds(3))).authStep(0);

        assertEnded("login.pid");
    }

    @Test
    void authStep_fails_namesTheReasonWithoutTheOutput() throws IOException {
        file.put("auth", List.of(Map.of("command", "tool login"), Map.of("command", "gone login",
                "authWaitForExit", true), Map.of("command", "sh x", "authWaitForExit", true), Map.of("command", "")));
        program("tool", "echo code-1234; exit 5");
        McpCliDriver driver = driver();

        assertThat(driver.authSteps()).isEqualTo(4);
        assertThat(driver.authStep(0)).isEqualTo(failure("mcp 'demo' auth step 0 failed: rc=5"));
        assertThat(driver.authStep(1)).isEqualTo(failure("mcp 'demo' auth step 1 failed (CLI binary missing): "
                + "failed to start auth: [Errno 2] No such file or directory: 'gone'"));
        assertThat(driver.authStep(2)).isEqualTo(failure("mcp 'demo' auth step 2 failed: failed to start auth: "
                + "refusing to run shell binary 'sh' as first arg"));
        assertThat(driver.authStep(3)).isEqualTo(
                failure("mcp 'demo' auth step 3 failed: no command for this platform"));
        assertThat(driver.authStep(9)).isEqualTo(
                failure("mcp 'demo' auth step 9 failed: auth step 9 out of range (have 4)"));
    }

    @Test
    void urlIn_incompleteText_waitsForTheEndOfTheAddress() {
        assertThat(McpCliLogins.urlIn("x https://a.example/par", "a.example", false)).isEmpty();
        assertThat(McpCliLogins.urlIn("x https://a.example/par", "a.example", true))
                .isEqualTo("https://a.example/par");
        assertThat(McpCliLogins.urlIn("https://b.example HTTPS://a.example/1 ", "a.example", false))
                .isEqualTo("HTTPS://a.example/1");
        assertThat(McpCliLogins.urlIn("https://b.example/2 ", "a.example", false)).isEqualTo("https://b.example/2");
        assertThat(McpCliLogins.urlIn("javascript:alert(1) file:///etc a.example", "a.example", true)).isEmpty();
    }

    @Test
    void status_pattern_isARegularExpressionOrAText() throws IOException {
        file.put("status", "tool status");
        file.put("statusMatchJson", Map.of("ignored", "x"));
        program("tool", "echo '{\"authenticated\" : true}'; echo '[a' >&2");

        file.put("statusMatch", "\"authenticated\"\\s*:\\s*true");
        assertThat(driver().status().isLoggedIn()).isTrue();
        file.put("statusMatch", "\"authenticated\"\\s*:\\s*false");
        assertThat(driver().status()).isEqualTo(new McpCliDriver.Status(false, List.of("statusMatch")));
        file.put("statusMatch", "[a");
        assertThat(driver().status().isLoggedIn()).isTrue();
    }

    @Test
    void status_fields_areComparedAsText() throws IOException {
        file.put("status", "tool status");
        file.put("statusMatchJson", Map.of("authenticated", "true", "identity", "User"));

        program("tool", "echo 'note'; echo '{\"authenticated\": true, \"identity\": \"user\"}'; echo 'warn' >&2");
        assertThat(driver().status().isLoggedIn()).isTrue();
        program("tool", "echo '{\"authenticated\": true, \"identity\": \"guest\"}'");
        assertThat(driver().status()).isEqualTo(new McpCliDriver.Status(false, List.of("identity")));
        program("tool", "echo 'not logged in'; exit 1");
        assertThat(driver().status().isLoggedIn()).isFalse();
    }

    @Test
    void status_withoutMatch_isTheExitCode() throws IOException {
        assertThat(driver().status().isLoggedIn()).isFalse();
        assertThat(driver().hasStatusCommand()).isFalse();

        file.put("status", "tool status");
        program("tool", "exit 0");
        assertThat(driver().status().isLoggedIn()).isTrue();
        program("tool", "exit 1");
        assertThat(driver().status().isLoggedIn()).isFalse();
    }

    @Test
    void unauth_runsTheCommand_andAcceptsAFailure() throws IOException {
        driver().unauth();
        file.put("unAuth", "tool logout --yes");
        program("tool", "echo \"$*\" > out; exit 1");

        driver().unauth();

        assertThat(directory.resolve("out")).content().isEqualTo("logout --yes\n");
    }

    private static AuthStep failure(String message) {
        return new AuthStep(false, "", false, message);
    }

    private void login(String output) throws IOException {
        file.put("auth", Map.of("linux", "tool login"));
        file.put("authUrlDomain", "login.example");
        file.put("authWaitForExit", true);
        program("tool", LOGIN + output + "\nwait");
    }

    private McpCliDriver driver() {
        return driver(LIMITS);
    }

    private McpCliDriver driver(Limits limits) {
        return new McpCliDriver(item(), mcp, Map.of(), Map.of("PATH", path()), limits);
    }

    private String path() {
        return bin + ":/usr/bin:/bin";
    }

    private McpPackage item() {
        Map<String, Object> credentials = Map.of("fields", List.of(Map.of("key", "DEMO_TOKEN", "required", true)));
        return new McpPackage(directory, "demo", McpPackage.ORIGIN_HUB, "1.0.0", "demo", "", McpPackage.TYPE_CLI,
                new LinkedHashMap<>(file), McpPackage.CREDENTIALS_TOKEN, credentials, null, List.of(), Map.of());
    }

    /**
     * Writes a script that runs in the test directory.
     *
     * @param name name of the program
     * @param body shell commands of the script
     * @throws IOException when the script cannot be written
     */
    private void program(String name, String body) throws IOException {
        Path script = bin.resolve(name);
        Files.writeString(script, "#!/bin/sh\ncd '" + directory + "'\n" + body + "\n");
        assertThat(script.toFile().setExecutable(true)).isTrue();
    }

    private void awaitContent(String name) {
        Path written = directory.resolve(name);
        await().until(() -> Files.exists(written) && !Files.readString(written).isBlank());
    }

    private ProcessHandle process(String pidFile) throws IOException {
        return ProcessHandle.of(Long.parseLong(Files.readString(directory.resolve(pidFile)).strip())).orElseThrow();
    }

    private void assertEnded(String pidFile) throws Exception {
        long pid = Long.parseLong(Files.readString(directory.resolve(pidFile)).strip());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (isRunning(pid) && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat(isRunning(pid)).as("process %d of %s runs", pid, pidFile).isFalse();
    }

    /**
     * Tells whether a process runs. In a container whose first process does not collect ended processes, a killed
     * grandchild stays in the process table as a zombie, and Java reports it as alive.
     *
     * @param pid the process
     * @return false when it has ended, also when nobody has collected it yet
     */
    private static boolean isRunning(long pid) {
        if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) {
            return false;
        }
        Path state = Path.of("/proc", Long.toString(pid), "stat");
        try {
            // The state follows the name of the program, which is in brackets and can contain any character.
            String line = Files.readString(state);
            return line.charAt(line.lastIndexOf(')') + 2) != 'Z';
        } catch (IOException e) {
            // Not Linux, or the process has just been collected.
            return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent();
        }
    }
}
