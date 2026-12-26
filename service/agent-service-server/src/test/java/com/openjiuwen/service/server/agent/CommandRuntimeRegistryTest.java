/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Covers the ownership rules of {@link CommandRuntimeRegistry}: one runtime per workspace, created on demand
 * together with its directory, closed when its last user releases it, and the process-wide interrupt and
 * shutdown that reach every open runtime.
 *
 * <p>{@link ManagedCommandRuntime} is final and starts no process without bubblewrap, so closure is observed
 * through its state: a closed runtime refuses to execute.
 *
 * @since 2026-12-19
 */
class CommandRuntimeRegistryTest {

    @TempDir
    Path home;

    @Test
    void createsTheWorkspaceDirectoryOnFirstUse() throws IOException {
        Path workspace = home.resolve("workspace").resolve("projects").resolve("session-1");
        try (CommandRuntimeRegistry registry = new CommandRuntimeRegistry()) {
            ManagedCommandRuntime runtime = registry.acquire(workspace);

            assertThat(Files.isDirectory(workspace)).isTrue();
            assertThat(runtime.workspaceRoot()).isEqualTo(workspace.toRealPath());
        }
    }

    @Test
    void returnsTheSameRuntimeForOneWorkspaceAndAnotherForAnother() {
        Path first = home.resolve("one");
        Path second = home.resolve("two");
        try (CommandRuntimeRegistry registry = new CommandRuntimeRegistry()) {
            ManagedCommandRuntime one = registry.acquire(first);
            ManagedCommandRuntime again = registry.acquire(first);
            ManagedCommandRuntime two = registry.acquire(second);

            assertThat(again).isSameAs(one);
            assertThat(two).isNotSameAs(one);
            // two holders: the first release must not close the runtime
            registry.release(first);
            assertThat(isOpen(one)).isTrue();

            registry.release(first);
            assertThat(isOpen(one)).isFalse();
            registry.release(second);
        }
    }

    @Test
    void aWorkspaceAcquiredAgainAfterReleaseGetsANewRuntime() {
        Path workspace = home.resolve("shared");
        List<Path> created = new ArrayList<>();
        try (CommandRuntimeRegistry registry = new CommandRuntimeRegistry(workspace1 -> {
            created.add(workspace1);
            return new ManagedCommandRuntime(workspace1, Map.of());
        })) {
            ManagedCommandRuntime first = registry.acquire(workspace);
            registry.release(workspace);
            ManagedCommandRuntime second = registry.acquire(workspace);

            assertThat(second).isNotSameAs(first);
            assertThat(created).containsExactly(workspace.toAbsolutePath().normalize(),
                    workspace.toAbsolutePath().normalize());
            registry.release(workspace);
        }
    }

    @Test
    void releaseOfAnUnknownWorkspaceIsIgnored() {
        try (CommandRuntimeRegistry registry = new CommandRuntimeRegistry()) {
            registry.release(home.resolve("never-acquired"));

            // nothing was acquired, so nothing was created either
            assertThat(Files.exists(home.resolve("never-acquired"))).isFalse();
        }
    }

    @Test
    void refusesToHandOutARuntimeOnceClosed() {
        CommandRuntimeRegistry registry = new CommandRuntimeRegistry();
        registry.acquire(home);
        registry.close();

        assertThatThrownBy(() -> registry.acquire(home)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    void closeStopsEveryOpenRuntimeAndIsIdempotent() {
        CommandRuntimeRegistry registry = new CommandRuntimeRegistry();
        ManagedCommandRuntime first = registry.acquire(home.resolve("a"));
        ManagedCommandRuntime second = registry.acquire(home.resolve("b"));

        registry.close();
        registry.close();

        assertThat(isOpen(first)).isFalse();
        assertThat(isOpen(second)).isFalse();
    }

    @Test
    void cancelActiveIsSafeForAnEmptyRegistry() {
        try (CommandRuntimeRegistry registry = new CommandRuntimeRegistry()) {
            registry.cancelActive("session-9");
        }
    }

    /**
     * Whether a runtime still accepts work. {@code execute} checks {@code closed} before it checks for
     * bubblewrap, so the message tells the two reasons apart on a host without bubblewrap.
     *
     * @param runtime the runtime to probe
     * @return whether the runtime still accepts work
     */
    private static boolean isOpen(ManagedCommandRuntime runtime) {
        try {
            runtime.execute("probe", "true", Duration.ofSeconds(1), 1_024, List.of());
            return true;
        } catch (IllegalStateException error) {
            return !"command runtime is closed".equals(error.getMessage());
        }
    }
}
