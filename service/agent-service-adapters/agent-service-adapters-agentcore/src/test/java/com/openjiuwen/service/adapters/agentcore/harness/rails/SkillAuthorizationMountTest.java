/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.ApproveResult;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.harness.rails.skills.SkillLifecycleEvents;
import com.openjiuwen.harness.security.skillauthorization.GrantDecision;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillManifest;
import com.openjiuwen.harness.security.skillauthorization.SkillTrustLevel;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPermissionGate;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills.FileSkillGrantStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the permission rail projects the overlay of the active skill into the policy, stays out of
 * the calls the gate settled, and that the feature is mounted only when the policy asks for it.
 */
class SkillAuthorizationMountTest {

    private static final String SESSION = "s-1";
    private static final String CALL = "call-1";

    @TempDir
    Path temp;

    @Test
    void theOverlayOfTheActiveSkillRestrictsACall() {
        SkillGrantStore store = storeWithActiveGrant(Map.of("tools", Map.of("bash", "deny")));
        SkillAuthorizationMount.Mounted mount = SkillAuthorizationMount.mount(
                new SkillAuthorizationMount.MountRequest(store, policy(true), temp, List::of, () -> List.of(),
                        List.of("bash"), null, null, null, null));

        AgentCallbackContext context = context("bash", new HashMap<>());
        assertThat(mount.permission().resolveInterrupt(context, toolCall(context), null)).isInstanceOf(RejectResult.class);
    }

    @Test
    void withoutAnActiveSkillThePolicyDecidesAlone() {
        SkillGrantStore store = new SkillGrantStore();
        SkillAuthorizationMount.Mounted mount = SkillAuthorizationMount.mount(
                new SkillAuthorizationMount.MountRequest(store, policy(true), temp, List::of, () -> List.of(),
                        List.of("bash"), null, null, null, null));

        AgentCallbackContext context = context("bash", new HashMap<>());
        assertThat(mount.permission().resolveInterrupt(context, toolCall(context), null))
                .isInstanceOf(ApproveResult.class);
    }

    @Test
    void theOverlayIsIgnoredWhileTheSwitchIsOff() {
        SkillGrantStore store = storeWithActiveGrant(Map.of("tools", Map.of("bash", "deny")));
        SkillAuthorizationMount.Mounted mount = SkillAuthorizationMount.mount(
                new SkillAuthorizationMount.MountRequest(store, policy(false), temp, List::of, () -> List.of(),
                        List.of("bash"), null, null, null, null));

        AgentCallbackContext context = context("bash", new HashMap<>());
        assertThat(mount.permission().resolveInterrupt(context, toolCall(context), null))
                .isInstanceOf(ApproveResult.class);
    }

    @Test
    void aCallTheGateSettledIsNotEvaluatedAgain() {
        SkillAuthorizationMount.Mounted mount = SkillAuthorizationMount.mount(
                new SkillAuthorizationMount.MountRequest(new SkillGrantStore(), policy(true), temp, List::of,
                        () -> List.of(), List.of("bash"), null, null, null, null));
        ToolCall settled = new ToolCall(CALL, "function", SkillLifecycleEvents.SKILL_TOOL_NAME, "{}", 0);
        AgentCallbackContext handled = context(SkillLifecycleEvents.SKILL_TOOL_NAME,
                new HashMap<>(Map.of(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY, CALL)));
        AgentCallbackContext unhandled = context(SkillLifecycleEvents.SKILL_TOOL_NAME, new HashMap<>());

        assertThat(mount.permission().resolveInterrupt(handled, settled, null)).isInstanceOf(ApproveResult.class);
        assertThat(mount.permission().resolveInterrupt(unhandled, settled, null))
                .isNotInstanceOf(ApproveResult.class);
    }

    @Test
    void theFeatureIsMountedOnlyForAStoreAndASwitchedOnPolicy() {
        assertThat(SkillAuthorizationMount.mounted(new SkillAuthorizationMount.MountRequest(null, policy(true),
                temp, List::of, () -> List.of(), List.of("bash"), null, null, null, null))).isNull();
        assertThat(SkillAuthorizationMount.mounted(new SkillAuthorizationMount.MountRequest(new SkillGrantStore(),
                policy(false), temp, List::of, () -> List.of(), List.of("bash"), null, null, null, null))).isNull();

        SkillAuthorizationMount.Mounted mount = SkillAuthorizationMount.mounted(
                new SkillAuthorizationMount.MountRequest(new SkillGrantStore(), policy(true), temp, List::of,
                        () -> List.of(), List.of("bash"), null, null, null, null));

        assertThat(mount).isNotNull();
        assertThat(mount.featureSync()).as("an in-memory store has no persisted state to sync").isNull();
        assertThat(mount.gate().getPriority()).isEqualTo(95);
        assertThat(mount.permission().getPriority()).isLessThan(mount.gate().getPriority());
    }

    @Test
    void theCompleteToolReportsTheSkillCompleted() throws Exception {
        Tool tool = SkillAuthorizationMount.mount(
                new SkillAuthorizationMount.MountRequest(new SkillGrantStore(), policy(true), temp, List::of,
                        () -> List.of(), List.of("bash"), null, null, null, null)).completeTool();

        assertThat(tool.getCard().getName()).isEqualTo("skill_complete");
        assertThat(tool.invoke(Map.of("skill_name", "demo"))).isEqualTo(Map.of("skill_name", "demo",
                "completed", true));
    }

    @Test
    void aFileStoreIsBroughtInStepWithTheSwitchBeforeTheGateDecides() throws IOException {
        Path sessions = temp.resolve("sessions");
        Files.createDirectories(sessions.resolve(SESSION));
        Path data = temp.resolve("data");
        FileSkillGrantStore store = new FileSkillGrantStore(() -> sessions, () -> data);
        SkillManifest manifest = manifest(Map.of("tools", Map.of("bash", "allow")));
        store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, GrantDecision.LOCAL, CALL,
                store.getAuthorizationGeneration(SESSION));
        assertThat(store.listGrants(SESSION, "main")).hasSize(1);
        SkillAuthorizationMount.Mounted mount = SkillAuthorizationMount.mount(
                new SkillAuthorizationMount.MountRequest(store, policy(false), temp, List::of, () -> List.of(),
                        List.of("bash"), null, null, null, null));

        mount.featureSync().beforeToolCall(context("bash", new HashMap<>()));

        assertThat(store.listGrants(SESSION, "main")).as("the switch is off, the approval retires").isEmpty();
    }

    @Test
    void theMountedPermissionRailConsultsTheA4pGateBeforeAsking() {
        SkillGrantStore store = storeWithActiveGrant(Map.of("tools", Map.of("bash", "ask")));

        // Given no gate, a call the overlay asks about pauses for the user.
        assertThat(mountWith(store, null).permission()
                .resolveInterrupt(context("bash", new HashMap<>()), call(), null))
                .isInstanceOf(InterruptResult.class);

        // Given a gate that lets the call through, for instance because an A4P token covers it.
        assertThat(mountWith(store, (sessionId, toolName, arguments) -> A4PPermissionGate.Decision.approve())
                .permission().resolveInterrupt(context("bash", new HashMap<>()), call(), null))
                .isInstanceOf(ApproveResult.class);

        // Given a gate that refuses the call.
        assertThat(mountWith(store,
                (sessionId, toolName, arguments) -> A4PPermissionGate.Decision.reject("A4P_SCOPE_DENIED", "scope"))
                .permission().resolveInterrupt(context("bash", new HashMap<>()), call(), null))
                .isInstanceOf(RejectResult.class);
    }

    private SkillAuthorizationMount.Mounted mountWith(SkillGrantStore store, A4PPermissionGate a4pGate) {
        return SkillAuthorizationMount.mount(new SkillAuthorizationMount.MountRequest(store, policy(true), temp,
                List::of, () -> List.of(), List.of("bash"), null, null, null, a4pGate));
    }

    private static ToolCall call() {
        return new ToolCall(CALL, "function", "bash", "{\"command\":\"echo hello\"}", 0);
    }

    private static SkillGrantStore storeWithActiveGrant(Map<String, Object> overlay) {
        SkillGrantStore store = new SkillGrantStore();
        SkillManifest manifest = manifest(overlay);
        long generation = store.authorizationGeneration();
        store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, GrantDecision.LOCAL, CALL, generation);
        store.activatePending(SESSION, "main", "demo", manifest, CALL);
        assertThat(store.getActive(SESSION, "main")).isPresent();
        return store;
    }

    private static SkillManifest manifest(Map<String, Object> overlay) {
        return SkillManifest.builder()
                .skillName("demo")
                .source("test")
                .version("1")
                .trust(SkillTrustLevel.OTHER)
                .permissionsHash("hash-a")
                .skillMdHash("md-a")
                .overlay(new LinkedHashMap<>(overlay))
                .build();
    }

    /** @return a policy that allows the shell tool and leaves everything else to the default {@code ask} */
    private static Map<String, Object> policy(boolean skillAuthorization) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("enabled", true);
        policy.put("tools", Map.of("bash", "allow"));
        policy.put("defaults", "ask");
        policy.put("skill_authorization", Map.of("enabled", skillAuthorization));
        return policy;
    }

    private static AgentCallbackContext context(String tool, Map<String, Object> extra) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(new ToolCall(CALL, "function", tool, "{\"command\":\"echo hello\"}", 0));
        inputs.setToolName(tool);
        inputs.setToolArgs(Map.of("command", "echo hello"));
        AgentCallbackContext context = new AgentCallbackContext();
        context.setInputs(inputs);
        context.setSession(new TestSession());
        context.setExtra(extra);
        return context;
    }

    private static ToolCall toolCall(AgentCallbackContext context) {
        return (ToolCall) ((ToolCallInputs) context.getInputs()).getToolCall();
    }

    /** Session that keeps its state in memory. */
    private static final class TestSession implements AgentSessionApi {
        @Override
        public String getSessionId() {
            return SESSION;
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
