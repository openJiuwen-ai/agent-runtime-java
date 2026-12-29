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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests of {@link Proc} and {@link ProcessGroups}: Python {@code _Proc.terminate} (os.setsid + os.killpg) and
 * {@code Popen.returncode} text.
 *
 * <p>macOS has no {@code setsid} binary, so the group tests use a Perl stand-in that calls {@code POSIX::setsid}
 * and execs its arguments, which is what util-linux {@code setsid} does for a non-leader caller. They are skipped
 * on hosts without Perl or {@code kill}.
 */
class ProcTest {

    private static final Duration SHORT_GRACE = Duration.ofMillis(300);

    @TempDir
    Path tmp;

    @Test
    void exitCodeText_signalDeath_negativeSignalLikePython() {
        // Given / When / Then: JDK 128+N becomes Python -N on POSIX
        assertThat(Proc.exitCodeText(143, false)).isEqualTo("-15");
        assertThat(Proc.exitCodeText(137, false)).isEqualTo("-9");
        assertThat(Proc.exitCodeText(129, false)).isEqualTo("-1");
        assertThat(Proc.exitCodeText(159, false)).isEqualTo("-31");
    }

    @Test
    void exitCodeText_plainExitOrWindows_unchanged() {
        // Given / When / Then
        assertThat(Proc.exitCodeText(0, false)).isEqualTo("0");
        assertThat(Proc.exitCodeText(1, false)).isEqualTo("1");
        assertThat(Proc.exitCodeText(128, false)).isEqualTo("128");
        assertThat(Proc.exitCodeText(160, false)).isEqualTo("160");
        assertThat(Proc.exitCodeText(255, false)).isEqualTo("255");
        assertThat(Proc.exitCodeText(143, true)).isEqualTo("143");
    }

    @Test
    void findExecutable_pathAndPermissions_firstExecutableMatchWins() throws IOException {
        // Given: a non-executable file first on PATH, an executable one later
        Path first = Files.createDirectories(tmp.resolve("a"));
        Path second = Files.createDirectories(tmp.resolve("b"));
        Files.writeString(first.resolve("mytool"), "x");
        Path exe = script(second.resolve("mytool"), "#!/bin/sh\nexit 0\n");
        String path = first + java.io.File.pathSeparator + second;
        // When
        Optional<Path> found = ProcessGroups.findExecutable("mytool", path);
        // Then
        assertThat(found).contains(exe.toAbsolutePath());
        assertThat(ProcessGroups.findExecutable("surely-not-a-tool-xyz", path)).isEmpty();
        assertThat(ProcessGroups.findExecutable("surely-not-a-tool-xyz", null)).isEmpty();
    }

    @Test
    void wrap_withAndWithoutSetsid_prefixesOnlyWhenAvailable() {
        // Given
        ProcessGroups with = new ProcessGroups(Optional.of(Path.of("/usr/bin/setsid")), Optional.empty());
        // When / Then
        assertThat(with.wrap(List.of("python3", "-m", "x"))).containsExactly("/usr/bin/setsid", "python3", "-m", "x");
        assertThat(with.startsNewSession()).isTrue();
        assertThat(with.canSignalGroup()).isFalse();
        assertThat(ProcessGroups.NONE.wrap(List.of("python3"))).containsExactly("python3");
        assertThat(ProcessGroups.NONE.canSignalGroup()).isFalse();
    }

    @Test
    void terminate_groupSupport_killsDaemonisedGrandchildAndReportsMinus15() throws Exception {
        // Given: a leader that double-forks a grandchild out of its process tree (but not out of its group)
        ProcessGroups groups = posixGroups();
        Path pidFile = tmp.resolve("gc.pid");
        Proc proc = start(groups, "( sleep 60 & echo $! > '" + pidFile + "' ); exec sleep 60", SHORT_GRACE);
        long grandchild = awaitPid(pidFile);
        assertThat(proc.popen().toHandle().descendants().anyMatch(h -> h.pid() == grandchild)).isFalse();
        // When
        proc.terminate();
        // Then: the whole group got SIGTERM, Python reason text "-15"
        assertThat(awaitDead(grandchild)).isTrue();
        assertThat(proc.alive()).isFalse();
        assertThat(proc.exitCodeText()).isEqualTo("-15");
    }

    @Test
    void terminate_leaderIgnoresSigterm_groupSigkillAfterGrace() throws Exception {
        // Given: the leader ignores SIGTERM
        ProcessGroups groups = posixGroups();
        Path ready = tmp.resolve("ready");
        Proc proc = start(groups, "trap '' TERM; : > '" + ready + "'; while :; do sleep 1; done", SHORT_GRACE);
        awaitFile(ready);
        // When
        long t0 = System.nanoTime();
        proc.terminate();
        // Then: SIGKILL after the grace period, Python reason text "-9"
        assertThat(proc.popen().waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThanOrEqualTo(SHORT_GRACE);
        assertThat(proc.exitCodeText()).isEqualTo("-9");
    }

    @Test
    void terminate_brokenKillTool_fallsBackToProcessTree() throws Exception {
        // Given: setsid works, but the kill tool always fails
        posixGroups();
        Path badKill = script(tmp.resolve("badkill"), "#!/bin/sh\nexit 1\n");
        ProcessGroups groups = new ProcessGroups(Optional.of(fakeSetsid()), Optional.of(badKill));
        Proc proc = start(groups, "sleep 60 & wait", SHORT_GRACE);
        // When
        proc.terminate();
        // Then: the tree fallback still stops the leader
        assertThat(proc.popen().waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(proc.exitCodeText()).isEqualTo("-15");
    }

    @Test
    void terminate_noGroupSupport_killsLeaderAndDescendants() throws Exception {
        // Given: macOS-style fallback without setsid
        assumeTrue(!Proc.isWindows());
        Path pidFile = tmp.resolve("child.pid");
        Proc proc = start(ProcessGroups.NONE, "sleep 60 & echo $! > '" + pidFile + "'; wait", SHORT_GRACE);
        long child = awaitPid(pidFile);
        // When
        proc.terminate();
        // Then
        assertThat(awaitDead(child)).isTrue();
        assertThat(proc.alive()).isFalse();
        assertThat(proc.exitCodeText()).isEqualTo("-15");
    }

    @Test
    void terminate_concurrentGroups_allGroupsGone() throws Exception {
        // Given: many process groups, each with a daemonised grandchild
        ProcessGroups groups = posixGroups();
        int n = 16;
        List<Proc> procs = new ArrayList<>();
        List<Long> grandchildren = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Path pidFile = tmp.resolve("gc-" + i + ".pid");
            procs.add(start(groups, "( sleep 60 & echo $! > '" + pidFile + "' ); exec sleep 60", SHORT_GRACE));
            grandchildren.add(awaitPid(pidFile));
        }
        AtomicInteger ids = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(8, 8, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(n),
                r -> new Thread(r, "proc-test-" + ids.incrementAndGet()));
        try {
            // When: terminate all of them in parallel
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (Proc proc : procs) {
                futures.add(CompletableFuture.runAsync(proc::terminate, pool));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        // Then
        for (int i = 0; i < n; i++) {
            assertThat(procs.get(i).alive()).isFalse();
            assertThat(procs.get(i).exitCodeText()).isEqualTo("-15");
            assertThat(awaitDead(grandchildren.get(i))).isTrue();
        }
    }

    // -------------------------------------------------------------- helpers

    private ProcessGroups posixGroups() throws IOException {
        assumeTrue(!Proc.isWindows());
        Optional<Path> kill = ProcessGroups.findExecutable("kill", System.getenv("PATH"));
        assumeTrue(kill.isPresent(), "no kill binary");
        Optional<Path> setsid = ProcessGroups.findExecutable("setsid", System.getenv("PATH"));
        if (setsid.isEmpty()) {
            assumeTrue(ProcessGroups.findExecutable("perl", System.getenv("PATH")).isPresent(), "no perl");
            setsid = Optional.of(fakeSetsid());
        }
        return new ProcessGroups(setsid, kill);
    }

    private Path fakeSetsid() throws IOException {
        Path path = tmp.resolve("setsid");
        if (Files.exists(path)) {
            return path;
        }
        return script(path, "#!/usr/bin/env perl\nuse POSIX ();\nPOSIX::setsid() or die \"setsid: $!\";\n"
                + "exec { $ARGV[0] } @ARGV or die \"exec: $!\";\n");
    }

    private static Path script(Path path, String body) throws IOException {
        Files.writeString(path, body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        return path;
    }

    private Proc start(ProcessGroups groups, String shell, Duration grace) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(groups.wrap(List.of("/bin/sh", "-c", shell)));
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        return new Proc(process, new Proc.Location("default", 0, "/health", tmp, tmp.resolve("log")), 0.0, groups,
                grace);
    }

    private static long awaitPid(Path pidFile) throws Exception {
        awaitFile(pidFile);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            String text = Files.readString(pidFile).strip();
            if (!text.isEmpty()) {
                return Long.parseLong(text);
            }
            Thread.sleep(20);
        }
        throw new AssertionError("empty pid file " + pidFile);
    }

    private static void awaitFile(Path file) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(file)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("file not created: " + file);
            }
            Thread.sleep(20);
        }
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
