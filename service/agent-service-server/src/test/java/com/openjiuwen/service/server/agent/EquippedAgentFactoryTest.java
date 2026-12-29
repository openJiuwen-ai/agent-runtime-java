/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Covers the assembly of a turn: the order of its steps, and that whatever was acquired is released exactly once,
 * whichever step fails.
 *
 * @since 2026-12-23
 */
class EquippedAgentFactoryTest {
    @TempDir
    Path home;

    private final List<String> steps = new ArrayList<>();
    private final List<ManagedCommandRuntime> created = new ArrayList<>();
    private RuntimeException leaseFailure;
    private McpLease instanceLease = McpLease.none();
    private RuntimeException runtimeFailure;
    private RuntimeException buildFailure;
    private RuntimeException stopFailure;
    private HarnessOptions options;
    private EquippedAgentFactory.InstanceOptions instanceOptions = (options, request, workspace) -> { };

    private final CommandRuntimeRegistry runtimes = new CommandRuntimeRegistry(workspace -> {
        steps.add("runtime");
        throwIfSet(runtimeFailure);
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(workspace, Map.of());
        created.add(runtime);
        return runtime;
    });

    @Test
    void build_allStepsSucceed_runsThemInOrderAndReleasesOnStop() {
        AgentHandler agent = factory().build(profile(), equipment(), request("default"));

        assertThat(steps).containsExactly("lease tenant-a [amap]", "runtime", "build");
        assertThat(isOpen(created.get(0))).isTrue();

        agent.stop();
        agent.stop();

        assertThat(steps).containsExactly("lease tenant-a [amap]", "runtime", "build", "stop", "lease closed", "stop");
        assertThat(isOpen(created.get(0))).isFalse();
    }

    @Test
    void build_handsTheEquipmentToTheAgent() {
        factory().build(profile(), equipment(), request("default")).stop();

        assertThat(options.skillDirectories()).containsExactly(home.resolve("builtin").toString(),
                home.resolve("managed").toString(), home.resolve("legacy").toString());
        assertThat(options.disabledSkills()).containsExactly("pdf");
        assertThat(options.commandRuntime()).isSameAs(created.get(0));
        assertThat(options.isPermissionPolicyEnabled()).isTrue();
        // agent-core shares servers configured this way between all agents.
        assertThat(options.mcps()).isEmpty();

        factory().build(profile(), equipment(), request("full_access")).stop();
        assertThat(options.isPermissionPolicyEnabled()).isFalse();
    }

    @Test
    void build_instanceOptions_areAddedToThoseOfTheTurn() {
        instanceOptions = (builder, request, workspace) -> {
            steps.add("instance " + workspace.getFileName());
            builder.maxIterations(7);
        };

        factory().build(profile(), equipment(), request("default")).stop();

        assertThat(steps).containsSequence("runtime", "instance workspace", "build");
        assertThat(options.maxIterations()).isEqualTo(7);
        assertThat(options.disabledSkills()).containsExactly("pdf");
    }

    @Test
    void build_instanceOptionsFail_releasesTheLeaseOnce() {
        RuntimeException failure = new IllegalStateException("template unreadable");
        instanceOptions = (builder, request, workspace) -> {
            throw failure;
        };

        assertThatThrownBy(() -> factory().build(profile(), equipment(), request("default"))).isSameAs(failure);

        assertThat(steps).containsExactly("lease tenant-a [amap]", "runtime", "lease closed");
        assertThat(isOpen(created.get(0))).isFalse();
    }

    @Test
    void build_instanceServers_attachedWithThoseOfTheUserAndReleasedOnce() {
        instanceLease = new RecordingLease("template lease", List.of());

        AgentHandler agent = factory().build(profile(), equipment(), request("default"));
        options.mcpLease().attachTo("agent");
        agent.stop();
        agent.stop();

        assertThat(steps).containsExactly("lease tenant-a [amap]", "runtime", "build", "lease attached",
                "template lease attached", "stop", "lease closed", "template lease closed", "stop");
    }

    @Test
    void build_brokenInstanceServer_refusesOnlyTheTurnThatAskedForIt() {
        instanceLease = new RecordingLease("template lease", List.of("docs"));

        factory().build(profile(), TurnEquipment.NONE, request("default")).stop();
        steps.clear();
        TurnEquipment asking = new TurnEquipment(List.of(), Set.of(), "", List.of(), List.of("docs", "unknown"));

        assertThatThrownBy(() -> factory().build(profile(), asking, request("default")))
                .isInstanceOfSatisfying(McpUnavailableException.class, error -> {
                    assertThat(error.isPreset()).isTrue();
                    assertThat(error.names()).containsExactly("docs");
                });
        assertThat(steps).containsExactly("template lease closed");
    }

    @Test
    void build_withoutServers_doesNotAskForALease() {
        leaseFailure = new IllegalStateException("must not be asked");

        factory().build(profile(), TurnEquipment.NONE, request("default")).stop();

        assertThat(steps).containsExactly("runtime", "build", "stop");
    }

    @Test
    void build_serverUnavailable_acquiresNothingElse() {
        leaseFailure = new McpUnavailableException(List.of("amap"));

        assertThatThrownBy(() -> factory().build(profile(), equipment(), request("default"))).isSameAs(leaseFailure);

        assertThat(steps).containsExactly("lease tenant-a [amap]");
    }

    @Test
    void build_runtimeFails_releasesTheLeaseOnce() {
        runtimeFailure = new IllegalStateException("no directory");

        assertThatThrownBy(() -> factory().build(profile(), equipment(), request("default")))
                .isSameAs(runtimeFailure);

        assertThat(steps).containsExactly("lease tenant-a [amap]", "runtime", "lease closed");
    }

    @Test
    void build_agentFails_releasesRuntimeAndLeaseOnce() {
        Path workspace = home.resolve("workspace");
        ManagedCommandRuntime shared = runtimes.acquire(workspace);
        buildFailure = new IllegalStateException("bad model");

        assertThatThrownBy(() -> factory().build(profile(), equipment(), request("default"))).isSameAs(buildFailure);

        assertThat(steps).containsExactly("runtime", "lease tenant-a [amap]", "build", "lease closed");
        // The other user of the workspace still holds the runtime, so it was released once and not twice.
        assertThat(isOpen(shared)).isTrue();
        runtimes.release(workspace);
        assertThat(isOpen(shared)).isFalse();
    }

    @Test
    void stop_agentFails_stillReleasesRuntimeAndLease() {
        stopFailure = new IllegalStateException("stop failed");
        AgentHandler agent = factory().build(profile(), equipment(), request("default"));

        assertThatThrownBy(agent::stop).isSameAs(stopFailure);

        assertThat(isOpen(created.get(0))).isFalse();
        assertThat(steps).endsWith("stop", "lease closed");
    }

    private EquippedAgentFactory factory() {
        return new EquippedAgentFactory((scope, servers) -> {
            steps.add("lease " + scope + " " + servers.stream().map(McpServerSpec::name).toList());
            throwIfSet(leaseFailure);
            return new RecordingLease("lease", List.of());
        }, request -> instanceLease, runtimes, home.resolve("fallback"), instanceOptions,
                (profile, workspace, built) -> {
                    steps.add("build");
                    options = built;
                    throwIfSet(buildFailure);
                    return new RecordingAgent();
                });
    }

    private TurnEquipment equipment() {
        return new TurnEquipment(List.of(home.resolve("builtin"), home.resolve("managed"), home.resolve("legacy")),
                Set.of("pdf"), "tenant-a", List.of(new McpServerSpec("amap", McpServerSpec.SSE, "", List.of(), Map.of(),
                "http://localhost:1", Map.of(), null)));
    }

    private ServeRequest request(String permissionProfile) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("session-1");
        request.setMetadata(Map.of("workspace_dir", home.resolve("workspace").toString(), "permission_selection",
                permissionProfile));
        return request;
    }

    private static ModelProfile profile() {
        return new ModelProfile("model", "https://example.invalid", "key", "OpenAI", 0.0, 0.0, null, true, "model",
                null, true, 0);
    }

    private static void throwIfSet(RuntimeException failure) {
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * A closed runtime refuses to execute before it looks for bubblewrap.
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

    private final class RecordingLease implements McpLease {
        private final String name;
        private final List<String> missing;

        private RecordingLease(String name, List<String> missing) {
            this.name = name;
            this.missing = missing;
        }

        @Override
        public void attachTo(Object agent) {
            steps.add(name + " attached");
        }

        @Override
        public List<String> missing() {
            return missing;
        }

        @Override
        public void close() {
            steps.add(name + " closed");
        }
    }

    private final class RecordingAgent implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }

        @Override
        public void stop() {
            steps.add("stop");
            throwIfSet(stopFailure);
        }
    }
}
