/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Covers which turns may share an agent of the pool of the enterprise edition.
 *
 * @since 2026-12-25
 */
class PooledTurnFactoryTest {
    private static final ModelProfile PROFILE = new ModelProfile("model", "https://example.invalid", "key", "OpenAI",
            0.0, 0.0, null, true, "model", null, true, 0);

    private final AgentPool pool = AgentPool.of(EnterpriseEdition.resolve("enterprise", name -> null), Set.of());
    private final List<RecordingAgent> built = new ArrayList<>();
    private final RoutingAgentHandler.EquippedFactory builder = (profile, equipment, request) -> {
        RecordingAgent agent = new RecordingAgent();
        built.add(agent);
        return agent;
    };
    private final PooledTurnFactory factory = new PooledTurnFactory(pool, builder);

    @AfterEach
    void tearDown() {
        pool.close();
    }

    @Test
    void build_sameEquipment_reusesTheAgent() {
        turn(equipment(Set.of("pdf"), List.of()));
        turn(equipment(Set.of("pdf"), List.of()));

        assertThat(built).hasSize(1);
        assertThat(built.get(0).stops).isZero();
    }

    @Test
    void build_skillSwitchedOff_rebuildsTheAgent() {
        turn(equipment(Set.of(), List.of()));
        turn(equipment(Set.of("pdf"), List.of()));

        assertThat(built).extracting(agent -> agent.stops).containsExactly(1, 0);
    }

    @Test
    void build_turnWithServers_getsItsOwnAgentAndLeavesThePooledOne() {
        turn(equipment(Set.of(), List.of()));
        turn(equipment(Set.of(), List.of(server())));
        turn(equipment(Set.of(), List.of(server())));
        turn(equipment(Set.of(), List.of()));

        // The agents that held a lease stopped with their turns; the first one served the last turn again.
        assertThat(built).extracting(agent -> agent.stops).containsExactly(0, 1, 1);
    }

    @Test
    void build_agentLostItsServers_isReplacedOnceAndThenReused() {
        turn(equipment(Set.of(), List.of()));
        built.get(0).isReusable = false;
        turn(equipment(Set.of(), List.of()));
        turn(equipment(Set.of(), List.of()));

        assertThat(built).extracting(agent -> agent.stops).containsExactly(1, 0);

        built.get(1).isReusable = false;
        turn(equipment(Set.of(), List.of()));

        assertThat(built).extracting(agent -> agent.stops).containsExactly(1, 1, 0);
    }

    @Test
    void build_asksTheAgentForTheServersOfTheTurn() {
        turn(equipment(Set.of(), List.of()));
        turn(new TurnEquipment(List.of(Path.of("skills")), Set.of(), "tenant-a", List.of(), List.of("docs")));

        assertThat(built).hasSize(1);
        assertThat(built.get(0).asked).isEqualTo(List.of("docs"));
    }

    @Test
    void build_runWhoseWorkspaceIsDeleted_leavesNothingInThePool() {
        ServeRequest request = new ServeRequest();
        request.setMetadata(Map.of(AgentServerHandler.TENANT_KEY_KEY, "tenant-a", AgentServerHandler.SINGLE_USE_KEY,
                true));

        factory.build(PROFILE, equipment(Set.of(), List.of()), request).stop();

        assertThat(built).extracting(agent -> agent.stops).containsExactly(1);
    }

    @Test
    void build_sameSlotSpelledDifferently_reusesTheAgent() {
        turn(factory, equipment(Set.of(), List.of()), "agent", "/projects/one");
        turn(factory, equipment(Set.of(), List.of()), "", "/projects/one/");

        // The slot key follows the Python agent cache key: a blank mode is {@code agent}, and the project
        // directory is an absolute path whatever way it is spelled.
        assertThat(built).hasSize(1);
    }

    @Test
    void build_changedInstanceSettings_rebuildsTheAgent() {
        Map<String, Object> settings = new HashMap<>(Map.of("max_iterations", 8));
        PooledTurnFactory configured = new PooledTurnFactory(pool, builder, request -> Map.copyOf(settings));

        turn(configured, equipment(Set.of(), List.of()), "agent", "/projects/one");
        turn(configured, equipment(Set.of(), List.of()), "agent", "/projects/one");
        settings.put("max_iterations", 12);
        turn(configured, equipment(Set.of(), List.of()), "agent", "/projects/one");

        // A turn whose instance settings differ from the ones the agent was built with gets a rebuilt agent.
        assertThat(built).extracting(agent -> agent.stops).containsExactly(1, 0);
    }

    private void turn(TurnEquipment equipment) {
        turn(factory, equipment, "agent", "/projects/one");
    }

    private void turn(PooledTurnFactory factory, TurnEquipment equipment, String mode, String projectDir) {
        ServeRequest request = new ServeRequest();
        request.setMetadata(Map.of(AgentServerHandler.TENANT_KEY_KEY, "tenant-a", "mode", mode, "project_dir",
                projectDir));
        factory.build(PROFILE, equipment, request).stop();
    }

    private static TurnEquipment equipment(Set<String> disabledSkills, List<McpServerSpec> servers) {
        return new TurnEquipment(List.of(Path.of("skills")), disabledSkills, "tenant-a", servers);
    }

    private static McpServerSpec server() {
        return new McpServerSpec("amap", McpServerSpec.SSE, "", List.of(), Map.of(), "http://localhost:1", Map.of(),
                null);
    }

    private static final class RecordingAgent implements AgentHandler, ReusableAgent {
        private int stops;
        private boolean isReusable = true;
        private Collection<String> asked;

        @Override
        public boolean isReusable(Collection<String> mcpNames) {
            asked = mcpNames;
            return isReusable;
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public void stop() {
            stops++;
        }
    }
}
