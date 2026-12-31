/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.skills.SkillAuthorizationRail;
import com.openjiuwen.harness.rails.skills.SkillLifecycleEvents;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionSchema;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPermissionGate;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills.FileSkillGrantStore;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions.RememberedPermission;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Wires the skill authorization feature of an enterprise agent: the skill gate, the permission rail that
 * projects the overlay of the active skill, the tool that completes a skill and the rail that keeps the
 * persisted state of a session in step with the feature switch.
 *
 * <p>Python assembles the same pieces in the swarm server: the gate of the SDK, a permission rail that
 * composes the overlay of the active grant into the policy snapshot, a {@code skill_complete} tool, and a
 * {@code sync_feature_state} call before every tool call, so that a process that starts with the switch off
 * does not find the approvals an earlier process persisted.</p>
 *
 * @since 2026-12-25
 */
public final class SkillAuthorizationMount {
    private SkillAuthorizationMount() {
    }

    /** The gate, the permission rail that projects the overlay, and the tool that completes a skill. */
    public record Mounted(SkillAuthorizationRail gate, HarnessPermissionRail permission, Tool completeTool,
            DeepAgentRail featureSync, DeepAgentRail activeState) {
    }

    /**
     * Inputs of a skill authorization mount.
     *
     * @param store store the grants live in, {@code null} when the agent has no skill authorization
     * @param policy the permission policy the agent decides against
     * @param workspaceRoot directory the agent works in
     * @param registry supplies the registered skills, each a {@code SkillDescriptor} or a map with the same
     *        keys
     * @param skillDirectories supplies the directories a skill is looked up in when the registry has none
     * @param registeredTools names of every tool the agent offers
     * @param staleInvokeLimit turns without a skill tool call after which an active skill expires
     * @param policyProvider gives the effective permission policy of a conversation, {@code null} for the
     *        fixed policy
     * @param decisionSink receives the permission decisions the user asked to be remembered, {@code null}
     *        for none
     * @param a4pGate the A4P gate the permission rail consults before asking the user, {@code null} for none
     */
    public record MountRequest(SkillGrantStore store, Map<String, Object> policy, Path workspaceRoot,
            Supplier<List<?>> registry, Supplier<Object> skillDirectories, Collection<String> registeredTools,
            Integer staleInvokeLimit, Function<String, Map<String, Object>> policyProvider,
            Consumer<RememberedPermission> decisionSink, A4PPermissionGate a4pGate) {
    }

    /**
     * Reports whether the policy switches the skill authorization on.
     *
     * @param policy permission policy of the agent
     * @return whether the policy switches the skill authorization on
     */
    public static boolean enabled(Map<String, Object> policy) {
        return SkillPermissionSchema.isSkillAuthorizationEnabled(policy);
    }

    /**
     * Mounts the feature for an agent, or leaves it out when the store is missing or the policy keeps the
     * feature off.
     *
     * @param request inputs of the mount
     * @return the mounted pieces, or {@code null} when the store is missing or the policy keeps the feature
     *        off
     */
    public static Mounted mounted(MountRequest request) {
        Mounted pieces = null;
        if (request.store() != null && enabled(request.policy())) {
            pieces = mount(request);
        }
        return pieces;
    }

    /**
     * Mounts the feature. When the request carries a policy provider, the permission rail reads the policy
     * of each conversation from the provider, as it does without the feature; the gate decides against the
     * policy of a conversation without an id, like the tools the permission rail intercepts.
     *
     * @param request inputs of the mount
     * @return the mounted pieces
     */
    public static Mounted mount(MountRequest request) {
        Map<String, Object> policy = request.policy();
        Path root = request.workspaceRoot().toAbsolutePath().normalize();

        // The gate and the permission rail must read the same policy and the same workspace.
        PermissionEngine engine = new PermissionEngine(policy, null, null, root, null);
        SkillAuthorizationRail gate = SkillAuthorizationRail.builder()
                .engine(engine)
                .skillResolver(SkillAuthorizationRail.buildSkillRegistryResolver(request.registry(),
                        request.skillDirectories()))
                .grantStore(request.store())
                .configProvider(() -> policy)
                // A skill inside a directory the agent was given is preinstalled; anything else is a stranger.
                .prebuiltDirsProvider(request.skillDirectories())
                .builtinDirsProvider(request.skillDirectories())
                .build();
        // The permission rail follows the policy provider of the instance when there is one, and otherwise the
        // policy the gate decides against.
        // The rail keeps the A4P gate it has without the feature: a call an A4P token covers must not be
        // asked about again because an active skill projects its overlay into the policy.
        HarnessPermissionRail permission = request.policyProvider() == null
                ? new HarnessPermissionRail(policy, root, gate, request.registeredTools(), request.a4pGate())
                : new HarnessPermissionRail(request.policyProvider(), root, request.decisionSink(), gate,
                        request.registeredTools(), request.a4pGate());

        // Only a store that persists its state in session files carries the active skill and needs to be
        // brought in step with the switch.
        FileSkillGrantStore file = request.store() instanceof FileSkillGrantStore persisted ? persisted : null;
        BiConsumer<String, Boolean> featureSync = file == null ? null : file::syncFeatureState;
        return new Mounted(gate, permission, new SkillCompleteTool(),
                featureSync == null ? null : new SkillFeatureSyncRail(policy, featureSync),
                file == null ? null : new SkillActiveStateRail(file, request.staleInvokeLimit()));
    }

    /** Keeps the persisted state of the session in step with the feature switch, before the gate runs. */
    static final class SkillFeatureSyncRail extends DeepAgentRail {
        private static final Logger LOG = LoggerFactory.getLogger(SkillFeatureSyncRail.class);

        private final Map<String, Object> policy;
        private final BiConsumer<String, Boolean> sync;

        SkillFeatureSyncRail(Map<String, Object> policy, BiConsumer<String, Boolean> sync) {
            // One above the gate, so the state is current before the gate decides.
            setPriority(96);
            this.policy = policy;
            this.sync = sync;
        }

        @Override
        public void beforeToolCall(AgentCallbackContext context) {
            sync(context);
        }

        @Override
        public void afterToolCall(AgentCallbackContext context) {
            sync(context);
        }

        private void sync(AgentCallbackContext context) {
            if (context == null || context.getSession() == null || context.getSession().getSessionId() == null) {
                return;
            }
            String sessionId = context.getSession().getSessionId().strip();
            if (sessionId.isEmpty() || "default".equals(sessionId)) {
                return;
            }
            try {
                sync.accept(sessionId, SkillPermissionSchema.isSkillAuthorizationEnabled(policy));
            } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException
                    | SecurityException error) {
                // An unreadable state file yields no overlay either: nothing of the session is applied.
                LOG.warn("[skill_authorization] feature state not synced session={}", sessionId, error);
            }
        }
    }

    /** The tool a model calls when the skill it loaded has finished; the gate then retires the grant. */
    static final class SkillCompleteTool extends Tool {
        SkillCompleteTool() {
            super(ToolCard.builder()
                    .id(SkillLifecycleEvents.SKILL_COMPLETE_TOOL_NAME)
                    .name(SkillLifecycleEvents.SKILL_COMPLETE_TOOL_NAME)
                    .description("Call when the active skill finishes to release its temporary permissions.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of("skill_name", Map.of("type", "string")),
                            "required", List.of("skill_name")))
                    .notParallelSafe()
                    .build());
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
            Object name = inputs == null ? null : inputs.get("skill_name");
            if (name == null && kwargs != null) {
                name = kwargs.get("skill_name");
            }
            return Map.of("skill_name", name == null ? "" : String.valueOf(name), "completed", true);
        }
    }
}
