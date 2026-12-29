/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.security.skillauthorization.GrantDecision;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillManifest;
import com.openjiuwen.harness.security.skillauthorization.SkillTrustLevel;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills.FileSkillGrantStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the skill active in a session follows the loads and completions of the model, expires when
 * the model stops using it, and that a cancelled turn does not block a later load.
 */
class SkillActiveStateRailTest {

    private static final String SESSION = "s-1";
    private static final String CALL = "call-1";

    @TempDir
    Path temp;

    private FileSkillGrantStore store;
    private FileSkillGrantStore store() {
        return store;
    }

    @BeforeEach
    void setUp() throws IOException {
        Path sessions = temp.resolve("sessions");
        Files.createDirectories(sessions.resolve(SESSION));
        store = new FileSkillGrantStore(() -> sessions, () -> temp.resolve("data"));
    }

    @Test
    void aRootSkillLoadBecomesTheActiveSkillOfTheSession() {
        new SkillActiveStateRail(store).afterToolCall(load("demo", ToolOutput.success(Map.of("skill_content",
                "body"))));

        Map<String, Object> state = store().getActiveSkillState(SESSION);
        assertThat(state).containsEntry("active_skill", "demo").containsEntry("invokes_since_skill_tool", 0);
    }

    @Test
    void aFailedLoadOrAListingActivatesNothing() {
        SkillActiveStateRail rail = new SkillActiveStateRail(store);

        rail.afterToolCall(load("demo", ToolOutput.failure("Skill not found: demo")));
        rail.afterToolCall(load("demo", ToolOutput.success(Map.of("is_directory_listing", true))));

        assertThat(store().getActiveSkillState(SESSION)).isNull();
    }

    @Test
    void completionClearsOnlyTheSkillThatIsActive() {
        SkillActiveStateRail rail = new SkillActiveStateRail(store);
        rail.afterToolCall(load("demo", ToolOutput.success(Map.of("skill_content", "body"))));

        rail.afterToolCall(complete("other"));
        assertThat(store().getActiveSkillState(SESSION)).as("a completion of another skill is ignored")
                .containsEntry("active_skill", "demo");

        rail.afterToolCall(complete("demo"));
        assertThat(store().getActiveSkillState(SESSION)).isNull();
    }

    @Test
    void loadingAnotherSkillRetiresTheGrantsOfTheSkillThatWasActive() {
        SkillManifest demo = manifest("demo");
        store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), demo, GrantDecision.LOCAL, CALL,
                store.getAuthorizationGeneration(SESSION));
        store.activatePending(SESSION, "main", "demo", demo, CALL);
        assertThat(store.getGrant(SESSION, "main", "demo")).isPresent();
        SkillActiveStateRail rail = new SkillActiveStateRail(store);
        rail.afterToolCall(load("demo", ToolOutput.success(Map.of("skill_content", "body"))));

        rail.afterToolCall(load("other", ToolOutput.success(Map.of("skill_content", "another body"))));

        assertThat(store.getGrant(SESSION, "main", "demo")).as("retired when the active skill changed")
                .isEmpty();
        assertThat(store().isScopeInvalidated(SESSION, "main")).isTrue();
    }

    @Test
    void aSkillTheModelStopsUsingExpiresAfterTheLimit() {
        SkillActiveStateRail rail = new SkillActiveStateRail(store, 2);
        rail.afterToolCall(load("demo", ToolOutput.success(Map.of("skill_content", "body"))));

        rail.beforeInvoke(invoke(new HashMap<>()));
        rail.beforeInvoke(invoke(new HashMap<>()));
        assertThat(store().getActiveSkillState(SESSION)).as("two turns without the skill tool").isNotNull();

        rail.beforeInvoke(invoke(new HashMap<>()));

        assertThat(store().getActiveSkillState(SESSION)).as("the third turn expires the skill").isNull();
    }

    @Test
    void aTurnThatResumesAfterAnApprovalDoesNotCountAndADisabledLimitNeverExpires() {
        SkillActiveStateRail rail = new SkillActiveStateRail(store, 1);
        rail.afterToolCall(load("demo", ToolOutput.success(Map.of("skill_content", "body"))));

        Map<String, Object> resume = new HashMap<>();
        resume.put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL, true));
        rail.beforeInvoke(invoke(resume));
        rail.beforeInvoke(invoke(resume));
        assertThat(store().getActiveSkillState(SESSION)).isNotNull();

        SkillActiveStateRail never = new SkillActiveStateRail(store, 0);
        for (int turn = 0; turn < 8; turn++) {
            never.beforeInvoke(invoke(new HashMap<>()));
        }
        assertThat(store().getActiveSkillState(SESSION)).isNotNull();
    }

    @Test
    void aFreshLoadSwitchesTheScopeOfACancelledTurnBackOn() {
        SkillActiveStateRail rail = new SkillActiveStateRail(store);
        store.invalidateScope(SESSION, "main", "task_cancelled");
        assertThat(store().isScopeInvalidated(SESSION, "main")).isTrue();

        // The framework hands the same callback context to the hooks of one tool call.
        AgentCallbackContext call = load("demo", ToolOutput.success(Map.of("skill_content", "body")));
        rail.beforeToolCall(call);
        rail.afterToolCall(call);

        assertThat(store().isScopeInvalidated(SESSION, "main")).isFalse();
        assertThat(store().getActiveSkillState(SESSION)).containsEntry("active_skill", "demo");
    }

    @Test
    void aCallbackWithoutARealSessionChangesNothing() {
        SkillActiveStateRail rail = new SkillActiveStateRail(store);
        AgentCallbackContext context = load("demo", ToolOutput.success(Map.of("skill_content", "body")));
        context.setSession(new TestSession("default"));

        rail.beforeInvoke(context);
        rail.beforeToolCall(context);
        rail.afterToolCall(context);

        assertThat(temp.resolve("sessions").resolve("default")).doesNotExist();
        assertThat(store().getActiveSkillState(SESSION)).isNull();
    }

    private AgentCallbackContext load(String skill, ToolOutput output) {
        return call("skill_tool", skill, output);
    }

    private AgentCallbackContext complete(String skill) {
        return call("skill_complete", skill, ToolOutput.success(Map.of("completed", true)));
    }

    private AgentCallbackContext call(String tool, String skill, ToolOutput output) {
        ToolCall call = new ToolCall();
        call.setId(CALL);
        call.setName(tool);
        call.setArguments("{\"skill_name\":\"" + skill + "\"}");
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName(tool);
        inputs.setToolArgs(Map.of("skill_name", skill));
        inputs.setToolResult(output);
        AgentCallbackContext context = new AgentCallbackContext();
        context.setInputs(inputs);
        context.setSession(new TestSession(SESSION));
        context.setExtra(new HashMap<>());
        return context;
    }

    private static AgentCallbackContext invoke(Map<String, Object> extra) {
        AgentCallbackContext context = new AgentCallbackContext();
        context.setSession(new TestSession(SESSION));
        context.setExtra(extra);
        return context;
    }

    private static SkillManifest manifest(String name) {
        return SkillManifest.builder()
                .skillName(name)
                .source("test")
                .version("1")
                .trust(SkillTrustLevel.OTHER)
                .permissionsHash("hash-a")
                .skillMdHash("md-a")
                .build();
    }

    /** Session that keeps its state in memory. */
    private static final class TestSession implements AgentSessionApi {
        private final String sessionId;

        private TestSession(String sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> data) {
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }
    }
}
