/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * Deploy/delete of {@link SubprocessPodClient} with a real child: the child is started in its own session (Python
 * {@code preexec_fn=os.setsid}) and delete kills its whole process group (Python {@code os.killpg}), including a
 * daemonised grandchild. Needs {@code python3} and {@code kill}; on hosts without a {@code setsid} binary (macOS) a
 * Perl stand-in is used.
 */
class SubprocessPodLifecycleTest {

    private static final String LAUNCHER = String.join("\n",
            "import os, socket, sys, time",
            "port = int(os.environ['AGENT_HTTP_PORT'])",
            "pid = os.fork()",
            "if pid == 0:",
            "    if os.fork() == 0:",
            "        with open('grandchild.pid', 'w') as fh:",
            "            fh.write(str(os.getpid()))",
            "        time.sleep(120)",
            "        os._exit(0)",
            "    os._exit(0)",
            "os.waitpid(pid, 0)",
            "with open('pgid', 'w') as fh:",
            "    fh.write('%d %d' % (os.getpid(), os.getpgid(0)))",
            "srv = socket.socket()",
            "srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)",
            "srv.bind(('127.0.0.1', port))",
            "srv.listen(8)",
            "while True:",
            "    conn, _ = srv.accept()",
            "    conn.close()",
            "");

    @TempDir
    Path tmp;

    @Test
    void deployThenDelete_posixHost_childLeadsOwnGroupAndWholeGroupIsKilled() throws Exception {
        // Given
        assumeTrue(!Proc.isWindows());
        Optional<Path> python = ProcessGroups.findExecutable("python3", System.getenv("PATH"));
        Optional<Path> kill = ProcessGroups.findExecutable("kill", System.getenv("PATH"));
        assumeTrue(python.isPresent() && kill.isPresent(), "needs python3 and kill");
        Optional<Path> setsid = ProcessGroups.findExecutable("setsid", System.getenv("PATH"));
        if (setsid.isEmpty()) {
            assumeTrue(ProcessGroups.findExecutable("perl", System.getenv("PATH")).isPresent(), "needs perl");
            setsid = Optional.of(executable(tmp.resolve("setsid"),
                    "#!/usr/bin/env perl\nuse POSIX ();\nPOSIX::setsid() or die \"setsid: $!\";\n"
                            + "exec { $ARGV[0] } @ARGV or die \"exec: $!\";\n"));
        }
        Path launcher = tmp.resolve("launcher.py");
        Files.writeString(launcher, LAUNCHER, StandardCharsets.UTF_8);
        MockEnvironment env = new MockEnvironment();
        env.setProperty("AGENT_RUNTIME_SUBPROCESS_DATA_ROOT", tmp.resolve("pods").toString());
        env.setProperty("AGENT_RUNTIME_SUBPROCESS_PYTHON", python.get().toString());
        env.setProperty("AGENT_RUNTIME_SUBPROCESS_LAUNCHER_SCRIPT", launcher.toString());
        SubprocessPodClient client = new SubprocessPodClient(env,
                new SubprocessPodClient.Options("default", "127.0.0.1", 20.0, 0.1), Clock.systemUTC(),
                new ProcessGroups(setsid, kill));
        client.start();
        Map<String, Object> main = new HashMap<>();
        main.put("image", "agentserver:test");
        Map<String, Object> spec = new HashMap<>();
        spec.put("main_container", main);

        // When
        PodDeployInfo info = client.deploy(spec);
        Path workspace = client.dataRoot().resolve("pods").resolve(info.podId()).resolve("workspace");
        String[] ids = Files.readString(workspace.resolve("pgid")).strip().split(" ");
        long grandchild = readPid(workspace.resolve("grandchild.pid"));
        client.delete(info.podId(), info.namespace());

        // Then: the child was its own group leader, and the daemonised grandchild died with the group
        assertThat(ids[1]).isEqualTo(ids[0]);
        assertThat(awaitDead(grandchild)).isTrue();
        assertThat(awaitDead(Long.parseLong(ids[0]))).isTrue();
    }

    private static Path executable(Path path, String body) throws IOException {
        Files.writeString(path, body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        return path;
    }

    private static long readPid(Path file) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                String text = Files.readString(file).strip();
                if (!text.isEmpty()) {
                    return Long.parseLong(text);
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("pid file not written: " + file);
    }

    private static boolean awaitDead(long pid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                Thread.sleep(20);
            } else {
                return true;
            }
        }
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        return false;
    }
}
