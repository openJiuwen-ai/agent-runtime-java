/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.skills.SkillLifecycleEvents;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills.FileSkillGrantStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Tracks which skill is active in a session, from the moment its body loads until it completes, another
 * skill takes its place or it expires.
 *
 * <p>Ported from the Python {@code SkillActiveStateRail}. The active skill is state of the whole life of a
 * session: a new user task does not clear it, nor does the resume after an approval. It is cleared when
 * the skill completes ({@code skill_complete}), when another skill is loaded, when the session is deleted,
 * and when the model forgets to complete it: after {@code staleInvokeLimit} turns in a row without a call
 * of the skill tool, counted from each turn that starts without one, the state expires. The default limit
 * is 5; a limit of {@code 0} or less turns the expiry off.</p>
 *
 * <p>The state lives in the session file. Python reads it to inject the credentials of the active skill;
 * this runtime keeps the state and offers {@link FileSkillGrantStore#getActiveSkillState(String)} to
 * whoever needs it.</p>
 *
 * @since 2026-12-26
 */
public final class SkillActiveStateRail extends DeepAgentRail {
    /** Turns without a skill tool call after which a forgotten skill expires. */
    public static final int DEFAULT_STALE_INVOKE_LIMIT = 5;

    /** Key of the marker that a fresh skill load may switch the main scope back on. */
    static final String REVIVE_PENDING_KEY = "__jiuwenswarm_skill_revive_pending__";

    private static final Logger LOG = LoggerFactory.getLogger(SkillActiveStateRail.class);

    private final FileSkillGrantStore store;
    private volatile int staleInvokeLimit;

    /**
     * Creates the rail with the default expiry.
     *
     * @param store the store that holds the session files
     */
    public SkillActiveStateRail(FileSkillGrantStore store) {
        this(store, DEFAULT_STALE_INVOKE_LIMIT);
    }

    /**
     * Creates the rail.
     *
     * @param store the store that holds the session files
     * @param staleInvokeLimit turns without a skill tool call after which the active skill expires;
     *        {@code null} takes the default, {@code 0} or less turns the expiry off
     */
    public SkillActiveStateRail(FileSkillGrantStore store, Integer staleInvokeLimit) {
        setPriority(25);
        this.store = store;
        updateStaleInvokeLimit(staleInvokeLimit);
    }

    /**
     * Returns the number of turns after which a forgotten skill expires.
     *
     * @return the number of turns without a skill tool call before the active skill expires;
     *        {@code 0} or less means it never expires
     */
    public int staleInvokeLimit() {
        return staleInvokeLimit;
    }

    /**
     * Sets the expiry, as a configuration reload does.
     *
     * @param limit turns without a skill tool call after which the active skill expires; {@code null} takes
     *        the default, {@code 0} or less turns the expiry off
     */
    public void updateStaleInvokeLimit(Integer limit) {
        staleInvokeLimit = limit == null ? DEFAULT_STALE_INVOKE_LIMIT : limit.intValue();
    }

    /**
     * Expires a skill the model has stopped using; a turn that resumes after an approval does not count.
     *
     * @param context callback context of the turn
     */
    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        String sessionId = sessionId(context);
        if (sessionId == null || staleInvokeLimit <= 0 || isResumeInvoke(context)) {
            return;
        }
        update(sessionId, state -> {
            String active = text(state.get("active_skill"));
            if (active == null) {
                return state;
            }
            int invokes = state.get("invokes_since_skill_tool") instanceof Number count ? count.intValue() : 0;
            if (invokes >= staleInvokeLimit) {
                LOG.info("[SkillActiveStateRail] expired active '{}' after {} invokes session={}", active,
                        invokes, sessionId);
                return null;
            }
            state.put("invokes_since_skill_tool", invokes + 1);
            return state;
        }, false);
    }

    /**
     * Marks a fresh skill load that finds the main scope switched off, so the load may switch it back on.
     *
     * @param context callback context of the tool call
     */
    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        String sessionId = sessionId(context);
        if (sessionId == null || !(context.getInputs() instanceof ToolCallInputs inputs)
                || !SkillLifecycleEvents.SKILL_TOOL_NAME.equals(inputs.getToolName())
                || !(inputs.getToolCall() instanceof com.openjiuwen.core.foundation.llm.schema.ToolCall call)
                || call.getId() == null || call.getId().isEmpty()) {
            return;
        }
        if (store.isScopeInvalidated(sessionId, "main")) {
            extraOf(context).put(REVIVE_PENDING_KEY, call.getId());
        }
    }

    /**
     * Records the skill a root load activated, or clears the state when the active skill completes.
     *
     * @param context callback context of the tool call
     */
    @Override
    public void afterToolCall(AgentCallbackContext context) {
        String sessionId = sessionId(context);
        if (sessionId == null || !(context.getInputs() instanceof ToolCallInputs inputs)
                || !(inputs.getToolCall() instanceof com.openjiuwen.core.foundation.llm.schema.ToolCall call)) {
            return;
        }
        String toolName = inputs.getToolName() == null ? "" : inputs.getToolName();
        boolean isComplete = SkillLifecycleEvents.isSkillCompleteCall(toolName);
        if (!isComplete && !SkillLifecycleEvents.isRootSkillLoadCall(toolName, SkillLifecycleEvents
                .parseToolCallArguments(call))) {
            return;
        }
        Optional<SkillLifecycleEvents.SkillLifecycleEvent> extracted = SkillLifecycleEvents
                .extractSkillLifecycleEvent(context);
        String skillName = text(SkillLifecycleEvents.parseToolCallArguments(call).get("skill_name"));
        if (skillName == null) {
            return;
        }
        if (!isComplete && (extracted.isEmpty() || !SkillLifecycleEvents.isRootSkillLoad(extracted.get()))) {
            // Only a load that succeeded in reading the body of a skill activates it.
            return;
        }
        if (!isComplete && isDirectoryListing(inputs.getToolResult())) {
            // A call that only lists the skills of a directory activates nothing.
            return;
        }
        boolean shouldRevive = shouldReviveMain(context, call, isComplete);
        update(sessionId, state -> applyLifecycleEvent(sessionId, skillName, isComplete, state),
                shouldRevive);
    }

    private void update(String sessionId, java.util.function.UnaryOperator<Map<String, Object>> update,
            boolean shouldReviveMain) {
        try {
            if (!java.nio.file.Files.isDirectory(store.sessionDirectory(sessionId))) {
                // A late callback must not resurrect a deleted session.
                return;
            }
            store.updateActiveSkillState(sessionId, update, shouldReviveMain);
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | SecurityException error) {
            LOG.warn("[SkillActiveStateRail] state update failed session={}: {}", sessionId, error.toString());
        }
    }

    private static boolean shouldReviveMain(AgentCallbackContext context,
            com.openjiuwen.core.foundation.llm.schema.ToolCall call, boolean isComplete) {
        Map<String, Object> extra = context.getExtra();
        if (isComplete || extra == null || call.getId() == null
                || !call.getId().equals(extra.get(REVIVE_PENDING_KEY))) {
            return false;
        }

        // A fresh load by the user is new intent: the marker of a cancelled turn may go, in the same
        // transaction that stores this activation.
        extra.remove(REVIVE_PENDING_KEY);
        return true;
    }

    private static Map<String, Object> applyLifecycleEvent(String sessionId, String skillName,
            boolean isComplete, Map<String, Object> state) {
        String active = text(state.get("active_skill"));
        if (isComplete) {
            Map<String, Object> next = state;
            if (skillName.equals(active)) {
                LOG.info("[SkillActiveStateRail] skill_complete({}) session={} -> idle", skillName, sessionId);
                next = null;
            } else {
                LOG.warn("[SkillActiveStateRail] skill_complete({}) ignored: active is '{}' session={}",
                        skillName, active, sessionId);
            }
            return next;
        }
        if (active != null && !active.equals(skillName)) {
            LOG.info("[SkillActiveStateRail] switch active '{}' -> '{}' session={}", active, skillName,
                    sessionId);
        }
        state.put("active_skill", skillName);
        state.put("invokes_since_skill_tool", 0);
        state.remove("source_session");
        LOG.info("[SkillActiveStateRail] activated '{}' session={}", skillName, sessionId);
        return state;
    }

    private static boolean isDirectoryListing(Object result) {
        Object data = result instanceof com.openjiuwen.harness.tools.ToolOutput output ? output.getData() : result;
        return data instanceof Map<?, ?> values && Boolean.TRUE.equals(values.get("is_directory_listing"));
    }

    /**
     * Reports whether a turn resumes after an approval, which continues the task at hand rather than
     * leaving a skill idle.
     *
     * @param context callback context of the turn
     * @return whether the turn resumes after an approval
     */
    private static boolean isResumeInvoke(AgentCallbackContext context) {
        return context != null && context.getExtra() != null
                && context.getExtra().containsKey(InterruptConstants.RESUME_USER_INPUT_KEY);
    }

    /**
     * Resolves the id of a real session from a callback context.
     *
     * @param context callback context of the turn
     * @return the id of a real session, or {@code null} when the callback belongs to none
     */
    private static String sessionId(AgentCallbackContext context) {
        String sessionId = null;
        if (context != null && context.getSession() != null && context.getSession().getSessionId() != null) {
            String candidate = context.getSession().getSessionId().strip();
            if (FileSkillGrantStore.isRealSessionId(candidate)) {
                sessionId = candidate;
            }
        }
        return sessionId;
    }

    private static Map<String, Object> extraOf(AgentCallbackContext context) {
        Map<String, Object> extra = context.getExtra();
        if (extra == null) {
            extra = new LinkedHashMap<>();
            context.setExtra(extra);
        }
        return extra;
    }

    private static String text(Object value) {
        String converted = null;
        if (value != null) {
            converted = String.valueOf(value).strip();
        }
        return converted;
    }
}
