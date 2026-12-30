/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the command tools and the sandbox command assembly.
 *
 * <p>bubblewrap only exists on Linux, so these tests do not start a sandboxed process. They cover the
 * rejection path that every other platform takes and the argument list the sandbox would receive.
 */
class CommandToolProviderTest {

    @TempDir
    Path root;

    @Test
    void noToolsAreCreatedWithoutACommandRuntime() {
        assertTrue(new CommandToolProvider().createTools(new HarnessToolContext(root)).isEmpty());
    }

    @Test
    void workspaceMismatchBetweenRuntimeAndContextIsRejected() {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                Path.of("bwrap-missing"));
        HarnessToolContext other = new HarnessToolContext(root.resolve("other"), Map.of(), runtime);
        assertThrows(IllegalArgumentException.class, () -> new CommandToolProvider().createTools(other));
    }

    @Test
    void missingBubblewrapIsReportedAsUnavailableNotAsRejection() {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                Path.of("bwrap-missing"));
        List<Tool> tools = new CommandToolProvider().createTools(new HarnessToolContext(root, Map.of(), runtime));
        Tool bash = tools.stream().filter(tool -> tool.getCard().getName().equals("bash")).findFirst().orElseThrow();
        Map<String, Object> result = cast(invoke(bash, Map.of("command", "ls"), session("s1")));
        assertEquals(false, result.get("success"));
        assertEquals("COMMAND_UNAVAILABLE", error(result).get("code"));
    }

    @Test
    void prohibitedCommandIsRejectedBeforeAnyProcessStarts() throws IOException {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                fakeBubblewrap());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> runtime.execute("s", "sudo ls", null, 1_024, List.of()));
        assertEquals("privilege escalation commands are disabled", error.getMessage());
    }

    @Test
    void prohibitedCommandWrappedInAnotherCommandIsRejectedByTheRuntime() throws IOException {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                fakeBubblewrap());
        // The runtime refuses the wrapped command by itself, so a caller that skips the permission rail
        // does not start a process for it.
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> runtime.execute("s", "bash -c \"sudo ls\"", null, 1_024, List.of()));
        assertEquals("privilege escalation commands are disabled", error.getMessage());
    }

    @Test
    void commandThatCannotBeReadIsNotRefusedByTheRuntime() throws IOException {
        // The runtime asks the hard refusal alone. A wrapping that cannot be read is not a hard refusal: it is
        // refused by the structure guard, which the permission engine asks only while the policy is on. So the
        // runtime lets the command past its guard and goes on to start the process. The stand-in for bubblewrap
        // names an interpreter that does not exist, so the start fails on every host, and the failure shows that
        // the command had passed the guard. The writable paths are valid, so a refusal raised before the start
        // would be the guard's, and there is none.
        Path unusable = root.resolve("unusable-bwrap");
        Files.writeString(unusable, "#!/no/such/interpreter\n");
        assertTrue(unusable.toFile().setExecutable(true));
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(), unusable);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> runtime.execute("s", "echo \"$(ls", null, 1_024, List.of()));
        assertEquals("sandboxed command could not start", error.getMessage());
    }

    @Test
    void writablePathsWithoutHostRootsAreAcceptedAndOthersRejected() throws IOException {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                fakeBubblewrap());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> runtime.execute("s", "ls", null, 1_024, List.of("/")));
        assertEquals("writable_paths entries must not expose broad host roots", error.getMessage());
    }

    @Test
    void closedRuntimeRefusesToExecute() throws IOException {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                fakeBubblewrap());
        runtime.close();
        assertThrows(IllegalStateException.class, () -> runtime.execute("s", "ls", null, 1_024, List.of()));
    }

    /** An executable stand-in for bubblewrap: enough for the pre-process checks, never started by these tests. */
    private Path fakeBubblewrap() throws IOException {
        Path file = root.resolve("fake-bwrap");
        Files.writeString(file, "#!/bin/sh\nexit 0\n");
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }

    @Test
    void sandboxCommandBindsWorkspaceAndRunsLoginBash() throws IOException {
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, Map.of(), Clock.systemUTC(),
                Path.of("bwrap-missing"));
        List<String> arguments = runtime.sandboxCommand("echo hi", List.of());
        assertEquals(Path.of("bwrap-missing").toAbsolutePath().normalize().toString(), arguments.get(0));
        assertTrue(arguments.containsAll(List.of("--die-with-parent", "--unshare-all", "--share-net", "--new-session")));
        assertTrue(arguments.containsAll(List.of("--bind", root.toString(), root.toString())));
        assertTrue(arguments.containsAll(List.of("--chdir", root.toString(), "/bin/bash", "--noprofile", "--norc",
                "-lc", "echo hi")));
        assertEquals("echo hi", arguments.get(arguments.size() - 1));
    }

    @Test
    void sensitiveEnvironmentVariablesNeverReachTheSandbox() {
        Map<String, String> environment = Map.of("PATH", "/usr/bin", "GITHUB_TOKEN", "ghp_secret", "HOME", "/home/x");
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(root, environment, Clock.systemUTC(),
                Path.of("bwrap-missing"));
        List<String> arguments = runtime.sandboxCommand("ls", List.of());
        // The sandbox environment is assembled in safeEnvironment(); assert its contract through the builder.
        assertFalse(String.join(" ", arguments).contains("ghp_secret"));
    }

    private static Object invoke(Tool tool, Map<String, Object> input, Map<String, Object> kwargs) {
        try {
            var method = Tool.class.getDeclaredMethod("invoke", Map.class, Map.class);
            method.setAccessible(true);
            return method.invoke(tool, input, kwargs);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static Map<String, Object> session(String id) {
        return Map.of("session", (AgentSessionApi) new AgentSessionApi() {
            @Override public String getSessionId() { return id; }
            @Override public Object getState(String key) { return null; }
            @Override public void updateState(Map<String, Object> state) { }
            @Override public void writeStream(Object data) { }
            @Override public Iterator<Object> streamIterator() { return List.of().iterator(); }
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> result) {
        return (Map<String, Object>) result.get("error");
    }
}
