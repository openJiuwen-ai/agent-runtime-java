/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.tools.TodoTool;
import com.openjiuwen.service.adapters.agentcore.harness.event.SensitiveDataFilter;

import com.openjiuwen.service.adapters.agentcore.harness.rails.ToolProgressContext;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;
import com.openjiuwen.service.adapters.agentcore.harness.event.TodoSnapshot;
import com.openjiuwen.service.adapters.agentcore.harness.event.ToolDisplay;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Emit frontend stream events and enforce pause/abort checkpoints.
 *
 * <p>Translates {@code rails/stream_event_rail.py::HarnessStreamEventRail}.
 *
 * <p>Pause/abort state is owned by this Rail (not DeepAgent) so that
 * {@code interface.py} can call {@code rail.pause()} / {@code rail.resume()} /
 * {@code rail.abort()} without requiring changes to DeepAgent.
 *
 * <p>Java agent-core rails are synchronous (no async/await), so the Python
 * {@code asyncio.Event} pause gate is replaced by a {@link PauseGate} built on
 * a {@link CountDownLatch}. The pause check blocks the calling thread until
 * resumed or aborted; when aborted a {@link CancellationException} is thrown
 * to mimic Python's {@code asyncio.CancelledError}.
 *
 * @since 0.3.0
 */
public class HarnessStreamEventRail extends DeepAgentRail {
    private static final Logger LOG = LoggerFactory.getLogger(HarnessStreamEventRail.class);

    private static final Set<String> TODO_TOOL_NAMES = Set.of(
            "todo_create", "todo_get", "todo_list", "todo_modify");

    /** Key used in ctx.extra to carry session_id from before_invoke to checkpoints. */
    private static final String SID_KEY = "__jiuwenswarm_session_id__";
    private static final String SHELL_SID_TOKEN_KEY = "__jiuwenswarm_shell_session_token__";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Matches an absolute path or URL inside a failure message. */
    private static final Pattern FAILURE_LOCATION = Pattern.compile(
            "(?i)(?:https?://|[a-z]:[\\\\/]|/)[^\\s\"'<>]*");

    private Object deepAgent;
    private final String memberName;
    private final String role;

    // Per-session pause/abort state. Keyed by session_id (conversation_id).
    private final Map<String, Boolean> abortRequested = new HashMap<>();
    private final Map<String, PauseGate> pauseEvents = new HashMap<>();

    // Per-session conversation context
    private final Map<String, String> conversationIds = new HashMap<>();
    private final Map<String, AgentSessionApi> mainSessions = new HashMap<>();

    // Shared across sessions (same workspace -> same tool instance)
    private TodoTool mainTodoTool;

    // Track in-flight tool calls for cancellation status emission
    private final Map<String, Map<String, Object>> inflightToolCalls = new HashMap<>();

    // Store cancelled tool info for interrupt response (per-session)
    private final Map<String, List<Map<String, Object>>> cancelledToolResults = new HashMap<>();


    /**
     * Construct with an optional member name and role.
     *
     * @param memberName optional member display name
     * @param role       optional role label
     */
    public HarnessStreamEventRail(String memberName, String role) {
        this.memberName = memberName == null ? "" : memberName.strip();
        this.role = role == null ? "" : role.strip().toLowerCase();
    }

    /**
     * Default constructor.
     */
    public HarnessStreamEventRail() {
        this(null, null);
    }

    @Override
    public int priority() {
        return 80;
    }

    @Override
    public void init(Object agent) {
        this.deepAgent = agent;
    }

    @Override
    public void uninit(Object agent) {
        this.deepAgent = null;
    }

    /**
     * Reduce a tool failure to a message that is safe to show: sanitized, without file or URL locations and
     * bounded to 512 characters.
     *
     * <p>Taken from the private repository's team failure diagnostic, which is not migrated because team mode
     * is out of scope; the single-agent tool failure path needs the same guarantee.
     *
     * @param value the raw failure message, possibly {@code null}
     * @return the safe message
     */
    private static String safeFailureMessage(String value) {
        if (value == null || value.isBlank()) {
            return "Member operation failed without an error message";
        }
        String safe = FAILURE_LOCATION.matcher(SensitiveDataFilter.sanitize(value)).replaceAll("[location]")
                .replaceAll("[\\p{Cntrl}]", " ");
        return safe.length() > 512 ? safe.substring(0, 512) + "…" : safe;
    }

    // ------------------------------------------------------------------
    // Module-level helpers (translated from free functions)
    // ------------------------------------------------------------------

    /**
     * Extract the structured payload from a tool result object.
     *
     * <p>Mirrors Python {@code _structured_tool_result_payload}: prefers a
     * {@code detailedOutput} attribute, then falls back to Map/List instances.
     *
     * @param result the tool result
     * @return the structured payload, or {@code null}
     */
    private static Object structuredToolResultPayload(Object result) {
        if (result == null) {
            return null;
        }
        Object detailedOutput = getAttribute(result, "detailedOutput");
        if (detailedOutput == null) {
            detailedOutput = getAttribute(result, "detailed_output");
        }
        if (detailedOutput != null) {
            return detailedOutput;
        }
        if (result instanceof Map || result instanceof List) {
            return result;
        }
        return null;
    }

    /**
     * Parse the arguments of a tool call into a Map.
     *
     * <p>Arguments may already be a Map, or a JSON string. Invalid JSON returns
     * an empty map.
     *
     * @param toolCall the tool call (may be {@code null})
     * @return parsed arguments map (never {@code null})
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseToolCallArguments(Object toolCall) {
        Object rawArgs = toolCall == null ? null : getAttribute(toolCall, "arguments");
        if (rawArgs instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) rawArgs);
        }
        if (rawArgs instanceof String s) {
            if (s.isBlank()) {
                return new LinkedHashMap<>();
            }
            try {
                Object parsed = MAPPER.readValue(s, new TypeReference<Object>() {
                });
                if (parsed instanceof Map) {
                    return new LinkedHashMap<>((Map<String, Object>) parsed);
                }
                return new LinkedHashMap<>();
            } catch (Exception e) {
                return new LinkedHashMap<>();
            }
        }
        return new LinkedHashMap<>();
    }

    /**
     * Recursively extract a {@code ToolInterruptException} from a value (or its cause chain).
     *
     * @param value the value to inspect
     * @return the interrupt exception, or {@code null}
     */
    private static Object extractToolInterrupt(Object value) {
        if (value == null) {
            return null;
        }
        String className = value.getClass().getSimpleName();
        if ("ToolInterruptException".equals(className) && hasField(value, "request")) {
            return value;
        }
        // Walk the cause chain (Java Throwable.getCause, plus Python-style __cause__)
        for (String attrName : new String[]{"cause", "__cause__"}) {
            Object cause = getAttribute(value, attrName);
            if (cause != null && cause != value) {
                Object interrupt = extractToolInterrupt(cause);
                if (interrupt != null) {
                    return interrupt;
                }
            }
        }
        // Throwable.getCause() is not a field; use the method for Java exceptions.
        if (value instanceof Throwable t) {
            Throwable cause = t.getCause();
            if (cause != null && cause != value) {
                Object interrupt = extractToolInterrupt(cause);
                if (interrupt != null) {
                    return interrupt;
                }
            }
        }
        return null;
    }

    /**
     * Attach ask_user tool metadata so plain-query interrupts are not misclassified.
     *
     * @param valueObj the interrupt value object
     * @param toolArgs the tool call arguments
     * @return normalized value object (always a Map)
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeAskUserInterruptValue(Object valueObj, Map<String, Object> toolArgs) {
        if (valueObj instanceof Map) {
            Map<String, Object> v = (Map<String, Object>) valueObj;
            Object toolNameRaw = v.get("tool_name");
            String toolName = toolNameRaw == null ? "" : String.valueOf(toolNameRaw).strip();
            if ("ask_user".equals(toolName)) {
                return v;
            }
            if (v.get("tool_args") != null) {
                return v;
            }
            Map<String, Object> result = new LinkedHashMap<>(v);
            result.put("tool_name", "ask_user");
            result.put("tool_args", toolArgs);
            Object messageRaw = v.get("message");
            Object query = toolArgs.get("query");
            result.put("message",
                    (messageRaw != null ? messageRaw : (query != null ? query : "")).toString());
            return result;
        }

        Object toolNameRaw = valueObj == null ? null : getAttribute(valueObj, "tool_name");
        String toolName = toolNameRaw == null ? "" : String.valueOf(toolNameRaw).strip();
        Object existingArgs = valueObj == null ? null : getAttribute(valueObj, "tool_args");
        if ("ask_user".equals(toolName) && existingArgs != null) {
            return toMap(valueObj);
        }

        Object messageRaw = valueObj == null ? null : getAttribute(valueObj, "message");
        Object questionsRaw = valueObj == null ? null : getAttribute(valueObj, "questions");
        Object query = toolArgs.get("query");
        Object questions = (questionsRaw != null ? questionsRaw : toolArgs.get("questions"));
        if (questions == null) {
            questions = Collections.emptyList();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool_name", "ask_user");
        result.put("tool_args", toolArgs);
        result.put("message",
                (messageRaw != null ? messageRaw : (query != null ? query : "")).toString());
        result.put("questions", questions);
        return result;
    }

    /**
     * Build an {@code ask_user_question} payload from a tool interrupt.
     *
     * @param toolCall  the tool call that was interrupted
     * @param interrupt the extracted interrupt exception
     * @return the payload map, or {@code null}
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> askUserQuestionPayloadFromInterrupt(Object toolCall, Object interrupt) {
        Object request = getAttribute(interrupt, "request");
        Object tcIdRaw = request == null ? null : getAttribute(request, "tool_call_id");
        Object tcCallId = toolCall == null ? null : getAttribute(toolCall, "id");
        String requestId = "";
        if (tcIdRaw != null) {
            requestId = String.valueOf(tcIdRaw).strip();
        }
        if (requestId.isEmpty() && tcCallId != null) {
            requestId = String.valueOf(tcCallId).strip();
        }
        if (requestId.isEmpty()) {
            return null;
        }

        Map<String, Object> args = parseToolCallArguments(toolCall);
        Object valueObj = request;
        if (valueObj == null) {
            if (args.isEmpty()) {
                return null;
            }
            Object questions = args.getOrDefault("questions", Collections.emptyList());
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("tool_name", "ask_user");
            v.put("tool_args", args);
            v.put("questions", questions);
            valueObj = v;
        } else if (!args.isEmpty()) {
            valueObj = normalizeAskUserInterruptValue(valueObj, args);
        }

        return convertInteractionsToAskUserQuestion(
                Collections.singletonList(Map.of("id", requestId, "value", valueObj)));
    }

    private static boolean boolishFalse(Object value) {
        if (Boolean.FALSE.equals(value)) {
            return true;
        }
        if (value instanceof String s) {
            String t = s.strip().toLowerCase();
            return t.equals("false") || t.equals("0") || t.equals("no");
        }
        return false;
    }

    private static boolean boolishTrue(Object value) {
        if (Boolean.TRUE.equals(value)) {
            return true;
        }
        if (value instanceof String s) {
            String t = s.strip().toLowerCase();
            return t.equals("true") || t.equals("1") || t.equals("yes");
        }
        return false;
    }

    private static Boolean nonzeroExit(Object value) {
        if (value instanceof Boolean) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.strip()) != 0;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static final Pattern SUCCESS_FALSE_PATTERN = Pattern.compile(
            "\\bsuccess\\s*[:=]\\s*False\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXIT_CODE_PATTERN = Pattern.compile(
            "\\b(?:exit(?:[_ ]?code)?|returncode|return[_ ]code)\\s*[:= ]\\s*(-?\\d+)\\b",
            Pattern.CASE_INSENSITIVE);

    // ------------------------------------------------------------------
    // Pause / resume / abort API for interface.py
    // ------------------------------------------------------------------

    /**
     * Lazily get/create the pause gate for a session. New gates start in the
     * unpaused (open) state.
     *
     * @param sid the session id
     * @return the pause gate of the session
     */
    private synchronized PauseGate getPauseEvent(String sid) {
        PauseGate event = pauseEvents.get(sid);
        if (event == null) {
            event = new PauseGate();
            event.open();
            pauseEvents.put(sid, event);
        }
        return event;
    }

    /**
     * Block the calling thread while the session is paused.
     *
     * @param sessionId the id of the session
     */
    public void pause(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        getPauseEvent(sid).close();
    }

    /**
     * Resume a paused session and clear its abort flag.
     *
     * @param sessionId the id of the session
     */
    public void resume(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        synchronized (this) {
            abortRequested.remove(sid);
        }
        getPauseEvent(sid).open();
    }

    /**
     * Request abort for a session and unblock any pause wait.
     *
     * @param sessionId the id of the session
     */
    public void abort(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        synchronized (this) {
            abortRequested.put(sid, Boolean.TRUE);
        }
        getPauseEvent(sid).open();
        if (!sid.isEmpty()) {
            try {
                // TODO(jiuwenswarm): wire kill_shell_processes_for_session_tree
                //  (openjiuwen.core.sys_operation.shell_process_registry) once translated.
                Integer killed = killShellProcessesForSessionTree(sid);
                if (killed != null && killed > 0) {
                    LOG.info("[StreamEventRail] killed {} shell process(es) for session={}", killed, sid);
                }
            } catch (Exception e) {
                LOG.debug("[StreamEventRail] kill_commands_for_session failed", e);
            }
        }
    }

    /**
     * Clear the abort flag for a session.
     *
     * @param sessionId the id of the session
     */
    public void resetAbort(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        synchronized (this) {
            abortRequested.remove(sid);
        }
    }

    /**
     * Unblock the pause event for the next task without touching the abort flag.
     * <p>Called on cancel so a new task can start without being stuck at the
     * pause checkpoint. The abort flag is intentionally NOT cleared here.
     *
     * @param sessionId the id of the session
     */
    public void resetForNewTask(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        getPauseEvent(sid).open();
        synchronized (this) {
            conversationIds.remove(sid);
            mainSessions.remove(sid);
        }
    }

    /**
     * Remove ALL per-session state for a session.
     *
     * @param sessionId the id of the session
     */
    public void cleanupSession(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        synchronized (this) {
            abortRequested.remove(sid);
            pauseEvents.remove(sid);
            conversationIds.remove(sid);
            mainSessions.remove(sid);
            cancelledToolResults.remove(sid);
        }
    }

    /**
     * Get cancelled tool results collected during interrupt.
     *
     * @param sessionId the id of the session
     * @return the cancelled tool results collected during the interrupt
     */
    public synchronized List<Map<String, Object>> getCancelledToolResults(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        List<Map<String, Object>> bucket = cancelledToolResults.get(sid);
        if (bucket == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(bucket);
    }

    /**
     * Clear cancelled tool results after they've been retrieved.
     *
     * @param sessionId the id of the session
     */
    public synchronized void clearCancelledToolResults(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        cancelledToolResults.remove(sid);
    }

    /**
     * Collect cancelled tool info for interrupt response.
     *
     * @param sessionId only collect tools for this session; empty collects all
     */
    public void collectCancelledToolUpdates(String sessionId) {
        String sid = sessionId == null || sessionId.isEmpty() ? "default" : sessionId;
        List<Map<String, Object>> bucket;
        synchronized (this) {
            bucket = cancelledToolResults.computeIfAbsent(sid, k -> new ArrayList<>());
            List<Map<String, Object>> toRemove = new ArrayList<>();
            for (Map.Entry<String, Map<String, Object>> entry : inflightToolCalls.entrySet()) {
                Map<String, Object> info = entry.getValue();
                // Only collect tools matching the target session
                if (sessionId != null && !sessionId.isEmpty()
                        && !sessionId.equals(info.get("session_id"))) {
                    continue;
                }
                Object tc = info.get("tool_call");
                if (tc == null) {
                    continue;
                }
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("tool_name", String.valueOf(getAttribute(tc, "name")));
                record.put("tool_call_id", entry.getKey());
                record.put("result", "[Interrupted] Tool execution cancelled by user.");
                record.put("status", "error");
                bucket.add(record);
                toRemove.add(info);
                entry.getValue().clear();
            }
            for (Map<String, Object> info : toRemove) {
                inflightToolCalls.values().remove(info);
            }
        }
        LOG.info("[StreamEventRail] collected {} cancelled tools for session={}",
                bucket.size(), sessionId);
    }

    // ------------------------------------------------------------------
    // before_invoke / after_invoke
    // ------------------------------------------------------------------

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof InvokeInputs inputs)) {
            return;
        }
        // Subagents have no session on their before_invoke (session is null);
        // the main agent always has one.
        if (ctx.getSession() == null) {
            return;
        }
        String rawConvId = inputs.getConversationId();
        if (rawConvId == null) {
            rawConvId = "";
        }
        String sid = rawConvId.isEmpty() ? "default" : rawConvId;
        synchronized (this) {
            if (!rawConvId.isEmpty()) {
                conversationIds.put(sid, rawConvId);
            }
            mainSessions.put(sid, ctx.getSession());
        }
        Map<String, Object> extra = ensureExtra(ctx);
        extra.put(SID_KEY, sid);
        try {
            Object token = setShellSessionId(rawConvId.isEmpty() ? sid : rawConvId);
            if (token != null) {
                extra.put(SHELL_SID_TOKEN_KEY, token);
            }
        } catch (Exception e) {
            LOG.debug("[StreamEventRail] set_shell_session_id failed", e);
        }
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null) {
            return;
        }
        Object token = extra.remove(SHELL_SID_TOKEN_KEY);
        if (token == null) {
            return;
        }
        try {
            resetShellSessionId(token);
        } catch (Exception e) {
            LOG.debug("[StreamEventRail] reset_shell_session_id failed", e);
        }
    }

    // ------------------------------------------------------------------
    // before_model_call: pause check + context fix + compression info
    // ------------------------------------------------------------------

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        String sid = resolveSid(ctx, ctx.getSession());
        getPauseEvent(sid).await();
        synchronized (this) {
            if (Boolean.TRUE.equals(abortRequested.get(sid))) {
                throw new CancellationException("Agent abort requested");
            }
        }

        injectToolCallGoalSchema(ctx);

        ModelContext context = ctx.getContext();
        if (context != null) {
            if (!readImageMultimodalEnabled()) {
                int removed = MultimodalImageRail.stripImageContentFromModelContext(context);
                if (removed > 0) {
                    LOG.info("Removed {} image content block(s) from chat-model context", removed);
                }
            }
            fixIncompleteToolContext(ctx);
        }
    }

    /**
     * Inject {@code call_goal} into the ToolInfo parameters sent to the LLM.
     * <p>Mirrors Python {@code _inject_tool_call_goal_schema}. Must deep-copy the
     * parameters map so the injected {@code call_goal} does not leak into the
     * execution-side schema.
     *
     * @param ctx the callback context of the tool call
     */
    @SuppressWarnings("unchecked")
    private static void injectToolCallGoalSchema(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> toolObjects = inputs.getTools();
        if (toolObjects == null || toolObjects.isEmpty()) {
            return;
        }
        List<ToolInfo> tools = new ArrayList<>();
        for (Object tool : toolObjects) {
            if (tool instanceof ToolInfo info) {
                tools.add(info);
            }
        }
        if (tools.isEmpty()) {
            return;
        }
        List<Object> nextTools = new ArrayList<>();
        boolean isChanged = false;
        for (Object toolObj : tools) {
            Object paramsObj = getAttribute(toolObj, "parameters");
            if (!(paramsObj instanceof Map)) {
                nextTools.add(toolObj);
                continue;
            }
            Map<String, Object> params = (Map<String, Object>) paramsObj;
            Object props = params.get("properties");
            if (props instanceof Map && ((Map<String, Object>) props).containsKey("call_goal")) {
                nextTools.add(toolObj);
                continue;
            }
            Map<String, Object> cloned = deepCopy(params);
            ToolDisplay.injectCallGoalSchema(cloned);
            if (cloned.equals(params)) {
                nextTools.add(toolObj);
                continue;
            }
            // Use the ToolInfo builder to create an updated copy (model_copy equivalent).
            if (toolObj instanceof ToolInfo ti) {
                try {
                    nextTools.add(ToolInfo.builder()
                            .type(ti.getType())
                            .name(ti.getName())
                            .description(ti.getDescription())
                            .parameters(cloned)
                            .build());
                    isChanged = true;
                    continue;
                } catch (Exception exc) {
                    LOG.warn("[StreamEventRail] model_copy for call_goal failed; skip inject tool={} err={}",
                            ti.getName() != null ? ti.getName() : ti.getClass().getSimpleName(),
                            exc);
                }
            } else {
                // Reflection-based model_copy fallback for non-ToolInfo tool objects.
                Object copied = modelCopyWithParameters(toolObj, cloned);
                if (copied != null) {
                    nextTools.add(copied);
                    isChanged = true;
                    continue;
                }
            }
            // No model_copy / copy failed: never write back the original ToolInfo.
            nextTools.add(toolObj);
        }
        if (isChanged) {
            try {
                if (ctx.getInputs() instanceof ModelCallInputs mci) {
                    // setTools expects List<ToolInfo>; we built a mixed list, so cast.
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    List rawList = (List) nextTools;
                    mci.setTools(rawList);
                }
            } catch (Exception exc) {
                LOG.warn("[StreamEventRail] replace tools with call_goal schema failed: {}", exc);
            }
        }
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        emitContextUsage(ctx,
                memberName.isEmpty() ? null : memberName,
                role.isEmpty() ? null : role);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        String sid = resolveSid(ctx, ctx.getSession());
        getPauseEvent(sid).await();
        synchronized (this) {
            if (Boolean.TRUE.equals(abortRequested.get(sid))) {
                throw new CancellationException("Agent abort requested");
            }
        }

        AgentSessionApi session = ctx.getSession();
        if (session == null || !(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        ToolCall tc = (ToolCall) inputs.getToolCall();
        // Extract the call_goal produced by the main model, then strip it from
        // arguments so schema validation does not reject the tool call.
        Object rawArgs = tc != null ? tc.getArguments() : null;
        if (rawArgs == null) {
            rawArgs = inputs.getToolArgs();
        }
        ToolDisplay.ExtractResult extracted = ToolDisplay.extractCallGoal(rawArgs);
        String modelDisplay = extracted.name();
        Object cleanedArgs = extracted.cleaned();

        if (tc != null) {
            try {
                if (cleanedArgs instanceof String s) {
                    tc.setArguments(s);
                } else if (cleanedArgs instanceof Map) {
                    try {
                        tc.setArguments(MAPPER.writeValueAsString(cleanedArgs));
                    } catch (Exception e) {
                        tc.setArguments("{}");
                    }
                }
            } catch (Exception exc) {
                LOG.warn("[StreamEventRail] rewrite tool arguments without call_goal failed; tool_id={} err={}",
                        tc.getId(), exc);
            }
            inputs.setToolArgs(cleanedArgs);
        }
        emitToolCall(session, tc, modelDisplay);
        emitToolUpdate(session, tc, "in_progress");
        // Track in-flight tool call for cancellation
        if (tc != null && tc.getId() != null && !tc.getId().isEmpty()) {
            String tcId = tc.getId();
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("tool_call", tc);
            info.put("session", session);
            info.put("session_id", sid);
            synchronized (this) {
                inflightToolCalls.put(tcId, info);
            }
        }
    }

    // ------------------------------------------------------------------
    // after_tool_call: emit tool_result + todo.updated
    // ------------------------------------------------------------------

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        AgentSessionApi session = ctx.getSession();
        if (session == null || !(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }

        ToolCall tc = (ToolCall) inputs.getToolCall();
        String tcId = tc != null ? tc.getId() : "";
        if (tcId != null && !tcId.isEmpty()) {
            synchronized (this) {
                inflightToolCalls.remove(tcId);
            }
        }

        if (inputs.getToolResult()
                instanceof com.openjiuwen.core.singleagent.interrupt.ToolInterruptException interrupt) {
            // A pending approval is not a successful tool result. Forward the
            // typed interruption explicitly through Runtime's stream boundary.
            Map<String, Object> approval = new LinkedHashMap<>();
            approval.put("source", "permission_interrupt");
            approval.put("tool_call_id", tcId);
            approval.put("tool_name", inputs.getToolName());
            approval.put("message", interrupt.getRequest().getMessage());
            approval.put("context", interrupt.getRequest().getExtraFields());
            // Runtime 0.1.3 batches Core __interaction__ until iterator EOF,
            // while Core waits for input. A Swarm control chunk must be visible
            // immediately, without changing Core's persisted interrupt state.
            ResumedToolEvents.publish(session.getSessionId(), "permission.awaiting", approval);
            session.writeStream(new OutputSchema("permission.awaiting", 0, approval));
            return;
        }
        Object visibleResult = inputs.getToolResult();
        if (ctx.getException() != null || visibleResult instanceof Throwable) {
            Throwable failure = ctx.getException() != null ? ctx.getException() : (Throwable) visibleResult;
            visibleResult = Map.of("success", false, "error", Map.of("code", "TOOL_EXECUTION_FAILED",
                    "message", safeFailureMessage(failure.getMessage())));
        }
        emitToolResult(session, tc, visibleResult);
        emitAskUserQuestionIfInterrupted(session, tc, inputs.getToolName(),
                inputs.getToolResult(), ctx.getException());

        String toolName = inputs.getToolName();
        String sid = resolveSid(ctx, session);
        String convId;
        synchronized (this) {
            convId = conversationIds.getOrDefault(sid, "");
        }
        if (convId == null || convId.isEmpty()) {
            return;
        }
        if (TODO_TOOL_NAMES.contains(toolName)) {
            emitTodoUpdated(session, convId);
        }
    }

    // ------------------------------------------------------------------
    // on_model_exception: attempt context repair
    // ------------------------------------------------------------------

    @Override
    public void onModelException(AgentCallbackContext ctx) {
        if (ctx.getContext() != null) {
            LOG.info("[StreamEventRail] Attempting context repair after model exception");
            fixIncompleteToolContext(ctx);
        }
    }

    @Override
    public void onToolException(AgentCallbackContext ctx) {
        // No-op: the Python rail does not override on_tool_exception.
    }

    // ------------------------------------------------------------------
    // Private helpers (migrated from JiuSwarmReActAgent)
    // ------------------------------------------------------------------

    private String getPromptLanguage() {
        Object builder = getAttribute(deepAgent, "systemPromptBuilder");
        if (builder == null) {
            builder = getAttribute(deepAgent, "system_prompt_builder");
        }
        Object language = getAttribute(builder, "language");
        String lang = language == null ? "" : String.valueOf(language);
        return lang.isEmpty() ? "cn" : lang;
    }

    private boolean readImageMultimodalEnabled() {
        Object deepConfig = getAttribute(deepAgent, "deepConfig");
        if (deepConfig == null) {
            deepConfig = getAttribute(deepAgent, "_deep_config");
        }
        Object value = getAttribute(deepConfig, "enableReadImageMultimodal");
        if (value == null) {
            value = getAttribute(deepConfig, "enable_read_image_multimodal");
        }
        return Boolean.TRUE.equals(value);
    }

    private String toolInterruptedMessage(String toolName) {
        if ("en".equals(getPromptLanguage())) {
            return "[Tool interrupted] Tool " + toolName
                    + " was interrupted by the user and has no result.";
        }
        return "[工具执行被中断] 工具 " + toolName
                + " 执行过程中被用户打断，没有执行结果。";
    }

    private static String toolCallId(Object toolCall) {
        if (toolCall instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) toolCall;
            Object id = m.get("id");
            if (id == null || String.valueOf(id).isEmpty()) {
                id = m.get("tool_call_id");
            }
            return id == null ? "" : String.valueOf(id);
        }
        Object id = getAttribute(toolCall, "id");
        if (id == null || String.valueOf(id).isEmpty()) {
            id = getAttribute(toolCall, "tool_call_id");
        }
        return id == null ? "" : String.valueOf(id);
    }

    @SuppressWarnings("unchecked")
    private static String toolCallName(Object toolCall) {
        if (toolCall instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) toolCall;
            Object function = m.get("function");
            if (function instanceof Map) {
                Map<String, Object> fn = (Map<String, Object>) function;
                Object name = fn.get("name");
                if (name == null || String.valueOf(name).isEmpty()) {
                    name = m.get("name");
                }
                return name == null ? "" : String.valueOf(name);
            }
            Object name = m.get("name");
            return name == null ? "" : String.valueOf(name);
        }
        Object name = getAttribute(toolCall, "name");
        return name == null ? "" : String.valueOf(name);
    }

    /**
     * Map tool_call_id to the exact placeholder content emitted by this rail.
     *
     * @param messages the messages of the conversation
     * @return the tool call id to the placeholder content the rail emitted for it
     */
    private Map<String, String> toolInterruptPlaceholdersById(List<BaseMessage> messages) {
        Map<String, String> placeholders = new LinkedHashMap<>();
        for (BaseMessage message : messages) {
            if (!(message instanceof AssistantMessage am)) {
                continue;
            }
            List<ToolCall> toolCalls = am.getToolCalls();
            if (toolCalls == null) {
                continue;
            }
            for (Object toolCall : toolCalls) {
                String tcId = toolCallId(toolCall);
                if (tcId.isEmpty()) {
                    continue;
                }
                placeholders.put(tcId, toolInterruptedMessage(toolCallName(toolCall)));
            }
        }
        return placeholders;
    }

    /**
     * Map tool_call_id back to the originating assistant tool name.
     *
     * @param messages the messages of the conversation
     * @return the tool call id to the name of the tool the assistant called
     */
    private static Map<String, String> toolCallNamesById(List<BaseMessage> messages) {
        Map<String, String> names = new LinkedHashMap<>();
        for (BaseMessage message : messages) {
            if (!(message instanceof AssistantMessage am)) {
                continue;
            }
            List<ToolCall> toolCalls = am.getToolCalls();
            if (toolCalls == null) {
                continue;
            }
            for (Object toolCall : toolCalls) {
                String tcId = toolCallId(toolCall);
                if (tcId.isEmpty()) {
                    continue;
                }
                names.put(tcId, toolCallName(toolCall));
            }
        }
        return names;
    }

    private static String toolMessageText(ToolMessage message) {
        Object content = message.getContent();
        return content instanceof String ? (String) content : null;
    }

    private static String normalizeToolInterruptText(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    private boolean isLegacyToolInterruptPlaceholderText(String content, String toolName) {
        List<String> legacyTemplates = List.of(
                "[Tool execution interrupted] Tool " + toolName
                        + " was interrupted by user during execution, no result available.",
                "[Tool interrupted] Tool " + toolName
                        + " was interrupted by the user and has no result.",
                "[工具执行被中断] 工具 " + toolName + " 执行过程中被用户打断，没有执行结果。");
        String normalizedContent = normalizeToolInterruptText(content);
        for (String template : legacyTemplates) {
            if (normalizedContent.equals(normalizeToolInterruptText(template))) {
                return true;
            }
        }
        return false;
    }

    private boolean isToolInterruptPlaceholder(Object message,
                                               Map<String, String> placeholdersById,
                                               Map<String, String> toolNamesById) {
        if (!(message instanceof ToolMessage tm)) {
            return false;
        }
        String toolCallId = tm.getToolCallId();
        if (toolCallId == null || toolCallId.isEmpty()) {
            return false;
        }
        String expected = placeholdersById.get(toolCallId);
        String content = toolMessageText(tm);
        if (content == null || content.isEmpty()) {
            return false;
        }
        if (expected != null && content.equals(expected)) {
            return true;
        }
        String toolName = toolNamesById.getOrDefault(toolCallId, "");
        if (toolName.isEmpty()) {
            return false;
        }
        return isLegacyToolInterruptPlaceholderText(content, toolName);
    }

    /**
     * Resolve the per-session key used by this rail.
     *
     * @param ctx the callback context of the request
     * @param session the session API of the agent
     * @return the per-session key the rail uses
     */
    private String resolveSid(AgentCallbackContext ctx, AgentSessionApi session) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            Object sidObj = extra.get(SID_KEY);
            if (sidObj instanceof String s && !s.isEmpty()) {
                return s;
            }
        }
        if (session != null) {
            synchronized (this) {
                for (Map.Entry<String, AgentSessionApi> entry : mainSessions.entrySet()) {
                    if (session == entry.getValue()) {
                        if (extra != null) {
                            extra.put(SID_KEY, entry.getKey());
                        }
                        return entry.getKey();
                    }
                }
            }
        }
        return "default";
    }

    private static Map<String, Object> ensureExtra(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null) {
            extra = new HashMap<>();
            ctx.setExtra(extra);
        }
        return extra;
    }

    // ---- tool_call / tool_result / tool_update emit ----

    private void emitToolCall(AgentSessionApi session, ToolCall toolCall, String modelDisplayName) {
        try {
            String name = toolCall != null && toolCall.getName() != null ? toolCall.getName() : "";
            Object arguments = toolCall != null ? toolCall.getArguments() : null;
            Map<String, Object> toolCallPayload = new LinkedHashMap<>();
            toolCallPayload.put("name", name);
            toolCallPayload.put("arguments", arguments != null ? arguments : "");
            toolCallPayload.put("tool_call_id", toolCall != null && toolCall.getId() != null ? toolCall.getId() : "");

            String displayName = "";
            if (modelDisplayName != null && !modelDisplayName.isBlank()) {
                displayName = modelDisplayName.strip();
            } else {
                displayName = ToolDisplay.buildToolDisplayName(name, arguments);
            }
            if (!displayName.isEmpty()) {
                toolCallPayload.put("display_name", displayName);
            }
            ResumedToolEvents.publish(session.getSessionId(), "tool_call", Map.of("tool_call", toolCallPayload));
            session.writeStream(new OutputSchema("tool_call", 0,
                    Map.of("tool_call", toolCallPayload)));
        } catch (Exception e) {
            LOG.debug("tool_call emit failed", e);
        }
    }

    @SuppressWarnings("unchecked")
    private void emitToolResult(AgentSessionApi session, ToolCall toolCall, Object result) {
        try {
            Object rawOutput = structuredToolResultPayload(result);
            Map<String, Object> toolResultPayload = new LinkedHashMap<>();
            toolResultPayload.put("tool_name",
                    toolCall != null && toolCall.getName() != null ? toolCall.getName() : "");
            toolResultPayload.put("tool_call_id",
                    toolCall != null && toolCall.getId() != null ? toolCall.getId() : "");
            String resultStr = result != null ? String.valueOf(result) : "";
            if (resultStr.length() > 60000) {
                resultStr = resultStr.substring(0, 60000);
            }
            toolResultPayload.put("result", resultStr);
            if (rawOutput != null) {
                toolResultPayload.put("raw_output", rawOutput);
            }
            Boolean isErrorState = inferToolResultError(
                    rawOutput != null ? rawOutput : result);
            if (isErrorState != null) {
                toolResultPayload.put("success", !isErrorState);
                if (isErrorState) {
                    toolResultPayload.put("status", "error");
                    toolResultPayload.put("is_error", true);
                }
            }
            ResumedToolEvents.publish(session.getSessionId(), "tool_result", Map.of("tool_result", toolResultPayload));
            session.writeStream(new OutputSchema("tool_result", 0,
                    Map.of("tool_result", toolResultPayload)));
        } catch (Exception e) {
            LOG.debug("tool_result emit failed", e);
        }
    }

    private void emitAskUserQuestionIfInterrupted(AgentSessionApi session, ToolCall toolCall,
                                                  String toolName, Object result,
                                                  Exception exception) {
        if (toolName == null || !"ask_user".equals(toolName.strip())) {
            return;
        }
        Object interrupt = extractToolInterrupt(result);
        if (interrupt == null && exception != null) {
            interrupt = extractToolInterrupt(exception);
        }
        if (interrupt == null) {
            return;
        }
        Map<String, Object> payload = askUserQuestionPayloadFromInterrupt(toolCall, interrupt);
        if (payload == null || payload.isEmpty()) {
            LOG.debug("[StreamEventRail] ask_user interrupt payload unavailable");
            return;
        }
        try {
            session.writeStream(new OutputSchema("chat.ask_user_question", 0, payload));
        } catch (Exception e) {
            LOG.debug("ask_user question emit failed", e);
        }
    }

    private static void emitToolUpdate(AgentSessionApi session, ToolCall toolCall, String status) {
        try {
            Map<String, Object> toolUpdate = new LinkedHashMap<>();
            toolUpdate.put("tool_name",
                    toolCall != null && toolCall.getName() != null ? toolCall.getName() : "");
            toolUpdate.put("tool_call_id",
                    toolCall != null && toolCall.getId() != null ? toolCall.getId() : "");
            toolUpdate.put("arguments",
                    toolCall != null && toolCall.getArguments() != null ? toolCall.getArguments() : "");
            String statusVal = status == null ? "" : status.strip();
            toolUpdate.put("status", statusVal.isEmpty() ? "in_progress" : statusVal);

            ResumedToolEvents.publish(session.getSessionId(), "tool_update", Map.of("tool_update", toolUpdate));
            session.writeStream(new OutputSchema("tool_update", 0,
                    Map.of("tool_update", toolUpdate)));
        } catch (Exception e) {
            LOG.debug("tool_update emit failed", e);
        }
    }

    private void emitTodoUpdated(AgentSessionApi session, String sessionId) {
        TodoTool todoTool = getTodoTool();
        if (todoTool == null) {
            LOG.debug("[StreamEventRail] TodoListTool not available");
            return;
        }

        List<?> todosData;
        try {
            todosData = todoTool.load(sessionId);
        } catch (Exception e) {
            LOG.debug("[StreamEventRail] Failed to load todos: {}", e.getMessage());
            return;
        }

        List<Map<String, Object>> todos = formatTodosForFrontend(todosData);

        try {
            session.writeStream(new OutputSchema("todo.updated", 0,
                    Map.of("todos", todos)));
        } catch (Exception e) {
            LOG.debug("todo.updated emit failed", e);
        }
    }

    /**
     * Build and cache a {@link TodoTool} from the main agent's deep_config workspace.
     *
     * @return the todo tool, built on first use from the main agent's deep_config workspace
     */
    private TodoTool getTodoTool() {
        if (mainTodoTool != null) {
            return mainTodoTool;
        }
        Object da = deepAgent;
        if (da == null) {
            return null;
        }
        try {
            Object deepConfig = getAttribute(da, "deepConfig");
            if (deepConfig == null) {
                deepConfig = getAttribute(da, "_deep_config");
            }
            if (deepConfig == null) {
                return null;
            }
            String workspacePath = resolveWorkspaceTodoPath(deepConfig);
            if (workspacePath == null || workspacePath.isEmpty()) {
                return null;
            }
            mainTodoTool = new TodoTool(workspacePath);
            return mainTodoTool;
        } catch (Exception e) {
            LOG.debug("[StreamEventRail] Failed to create TodoListTool: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Resolve the TODO workspace path from a deep_config object.
     * <p>Python uses {@code deep_config.workspace.get_node_path(WorkspaceNode.TODO)}.
     * The Java equivalent of {@code WorkspaceNode} is not yet available, so this
     * resolves via reflection on a {@code workspace} attribute's
     * {@code getTodoPath}/{@code get_node_path} method, falling back to a
     * {@code workspaceDir/todo} directory.
     *
     * @param deepConfig the deep_config object of the agent
     * @return the path of the TODO file in the workspace
     */
    private static String resolveWorkspaceTodoPath(Object deepConfig) {
        Object workspace = getAttribute(deepConfig, "workspace");
        if (workspace == null) {
            workspace = getAttribute(deepConfig, "workspaceDir");
        }
        if (workspace == null) {
            return null;
        }
        // Try workspace.getTodoPath() / get_node_path(WorkspaceNode.TODO)
        for (String methodName : new String[]{"getTodoPath", "get_todo_path"}) {
            try {
                var m = workspace.getClass().getMethod(methodName);
                m.setAccessible(true);
                Object result = m.invoke(workspace);
                return result == null ? null : String.valueOf(result);
            } catch (NoSuchMethodException ignored) {
                // try next
            } catch (Exception e) {
                break;
            }
        }
        // Fallback: <workspaceDir>/todo
        Object wsDir = getAttribute(workspace, "dir");
        if (wsDir == null) {
            wsDir = workspace instanceof String ? workspace : null;
        }
        return wsDir == null ? null : String.valueOf(wsDir) + "/todo";
    }

    private static List<Map<String, Object>> formatTodosForFrontend(List<?> todosData) {
        return TodoSnapshot.formatTodosForFrontend(todosData);
    }

    @SuppressWarnings("unchecked")
    private static void emitContextUsage(AgentCallbackContext ctx, String memberName, String role) {
        AgentSessionApi session = ctx.getSession();
        if (session == null) {
            return;
        }
        ModelContext context = ctx.getContext();
        if (context == null) {
            return;
        }

        String modelName = null;
        try {
            Object agent = ctx.getAgent();
            if (agent != null) {
                Object config = getAttribute(agent, "_config");
                if (config == null) {
                    config = getAttribute(agent, "config");
                }
                if (config != null) {
                    Object mn = getAttribute(config, "model_name");
                    if (mn == null) {
                        mn = getAttribute(config, "modelName");
                    }
                    if (mn != null) {
                        modelName = String.valueOf(mn);
                    }
                }
            }
        } catch (Exception e) {
            LOG.debug("Failed to get model_name from ctx.agent", e);
        }

        try {
            Integer contextWindowTokens = (Integer) getAttribute(context, "_context_window_tokens");
            Object modelContextWindowTokensObj = getAttribute(context, "_model_context_window_tokens");
            Map<String, Integer> modelContextWindowTokens = null;
            if (modelContextWindowTokensObj instanceof Map) {
                modelContextWindowTokens = (Map<String, Integer>) modelContextWindowTokensObj;
            }
            int rawTotalTokens = ContextUtils.resolveContextMax(
                    modelName, contextWindowTokens, modelContextWindowTokens);

            Object response = null;
            if (ctx.getInputs() instanceof ModelCallInputs mci) {
                response = mci.getResponse();
            }
            int currentContextTokens = 0;
            if (response != null) {
                Object usageMetadata = getAttribute(response, "usageMetadata");
                if (usageMetadata == null) {
                    usageMetadata = getAttribute(response, "usage_metadata");
                }
                if (usageMetadata != null) {
                    // UsageMetadata is a POJO; read token keys via reflection.
                    for (String tokenKey : new String[]{"inputTokens", "input_tokens",
                            "promptTokens", "prompt_tokens", "totalTokens", "total_tokens"}) {
                        Object tokenValue = getAttribute(usageMetadata, tokenKey);
                        if (tokenValue instanceof Number n) {
                            currentContextTokens = n.intValue();
                            break;
                        }
                    }
                }
            }

            double rate = rawTotalTokens != 0
                    ? (double) currentContextTokens / rawTotalTokens * 100
                    : 0;

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("rate", rate);
            payload.put("context_max", rawTotalTokens);
            payload.put("tokens_used", currentContextTokens);
            if (role != null) {
                payload.put("role", role);
            }
            if (memberName != null) {
                payload.put("member_name", memberName);
            }

            session.writeStream(new OutputSchema("context.usage", 0, payload));
        } catch (Exception e) {
            LOG.debug("context_usage emit failed", e);
        }
    }

    // ------------------------------------------------------------------
    // JSON argument repair helpers
    // ------------------------------------------------------------------

    /**
     * Ensure tool call arguments are a valid JSON string.
     * <p>If arguments is a Map, convert to a JSON string. If arguments is a string,
     * attempt multi-stage repair before returning valid JSON. Returns {@code "{}"}
     * if all repair attempts fail.
     *
     * @param arguments the arguments of the tool call
     * @return the arguments as a valid JSON string, {@code "{}"} when every repair attempt fails
     */
    @SuppressWarnings("unchecked")
    private String ensureJsonArguments(Object arguments) {
        if (arguments instanceof Map) {
            return HarnessJson.stringify(arguments);
        }
        if (arguments instanceof String s) {
            String a = s.strip();
            if (a.isEmpty()) {
                return "{}";
            }
            // First attempt: direct parsing
            try {
                MAPPER.readValue(a, new TypeReference<Object>() {
                });
                return s;
            } catch (Exception ignored) {
                // fall through
            }

            // Second attempt: rule-based quote fixing
            String fixed = fixMissingQuotes(a);
            if (!fixed.equals(a)) {
                try {
                    Object parsed = MAPPER.readValue(fixed, new TypeReference<Object>() {
                    });
                    if (parsed instanceof Map) {
                        LOG.info("[_ensure_json_arguments] stage=rule_fix outcome=success");
                        return HarnessJson.stringify(parsed);
                    }
                } catch (Exception exc) {
                    LOG.warn("[_ensure_json_arguments] stage=rule_fix outcome=failed, error={}", exc);
                }
            } else {
                LOG.warn("[_ensure_json_arguments] stage=rule_fix outcome=failed");
            }
            LOG.warn("[_ensure_json_arguments] outcome=failed_all_stages");
            return "{}";
        }
        return "{}";
    }

    private static final Pattern WINDOWS_PATH_PATTERN = Pattern.compile(
            ":\\s+([A-Za-z]:/[^\\{\\[]*?)(?=\\s*[,\\}\\]])");
    private static final Pattern MISSING_END_QUOTE_PATTERN = Pattern.compile(
            ":\\s+(?!\"|true|false|null|\\d+|\\{|\\[|:|[A-Za-z]:/)([^\\s,}\\[\\]\"]+?)(?=\\s*[,}\\]])");
    private static final Pattern MISSING_KEY_QUOTE_PATTERN = Pattern.compile(
            "\\{\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\s*:");

    /**
     * Infer whether a tool result represents an error.
     *
     * @param value the tool result (may be Map, List, String, or other)
     * @return {@code Boolean.TRUE} for error, {@code Boolean.FALSE} for success, or {@code null} if unknown
     */
    @SuppressWarnings("unchecked")
    private static Boolean inferToolResultError(Object value) {
        if (value instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) value;
            if (m.containsKey("success")) {
                if (boolishFalse(m.get("success"))) {
                    return Boolean.TRUE;
                }
                if (boolishTrue(m.get("success"))) {
                    return Boolean.FALSE;
                }
            }
            if (boolishTrue(m.get("is_error")) || boolishTrue(m.get("isError"))) {
                return Boolean.TRUE;
            }
            Object status = m.get("status");
            if (status instanceof String s) {
                String t = s.strip().toLowerCase();
                if (t.equals("error") || t.equals("failed") || t.equals("failure")) {
                    return Boolean.TRUE;
                }
            }
            for (String key : new String[]{"exit_code", "exitCode", "returncode", "return_code"}) {
                Boolean isExitFailed = nonzeroExit(m.get(key));
                if (isExitFailed != null) {
                    return isExitFailed;
                }
            }
            for (String key : new String[]{"data", "raw_output", "rawOutput", "result"}) {
                Object nested = m.get(key);
                if (nested instanceof Map || nested instanceof List) {
                    Boolean isNestedError = inferToolResultError(nested);
                    if (isNestedError != null) {
                        return isNestedError;
                    }
                }
            }
            return null;
        }

        if (value instanceof List) {
            for (Object item : (List<?>) value) {
                Boolean isItemError = inferToolResultError(item);
                if (Boolean.TRUE.equals(isItemError)) {
                    return Boolean.TRUE;
                }
            }
            return null;
        }

        if (value instanceof String) {
            String text = ((String) value).strip();
            if (text.isEmpty()) {
                return null;
            }
            Object parsed = null;
            try {
                parsed = MAPPER.readValue(text, new TypeReference<Object>() {
                });
            } catch (Exception e) {
                parsed = null;
            }
            if (parsed instanceof Map || parsed instanceof List) {
                Boolean isParsedError = inferToolResultError(parsed);
                if (isParsedError != null) {
                    return isParsedError;
                }
            }
            if (SUCCESS_FALSE_PATTERN.matcher(text).find()) {
                return Boolean.TRUE;
            }
            if (text.startsWith("[ERROR]")) {
                return Boolean.TRUE;
            }
            Matcher exitMatch = EXIT_CODE_PATTERN.matcher(text);
            if (exitMatch.find()) {
                try {
                    return Integer.parseInt(exitMatch.group(1)) != 0;
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }
    /**
     * Attempt to fix missing quotes in a JSON string.
     * <p>Repairs: Windows paths, missing end quotes for string values, and missing
     * key quotes.
     *
     * @param jsonStr the JSON string to repair
     * @return the repaired JSON string
     */
    static String fixMissingQuotes(String jsonStr) {
        String s = jsonStr.strip();

        // Pattern 1: Fix Windows paths (D:/path, C:/path)
        s = WINDOWS_PATH_PATTERN.matcher(s).replaceAll(m -> ": \"" + m.group(1) + "\"");

        // Pattern 2: Fix missing end quote for string values (non-path)
        s = MISSING_END_QUOTE_PATTERN.matcher(s).replaceAll(m -> ": \"" + m.group(1) + "\"");

        // Pattern 3: Fix missing key quotes ({key: value} -> {"key": value})
        s = MISSING_KEY_QUOTE_PATTERN.matcher(s).replaceAll("{\"$1\":");

        return s;
    }

    // ------------------------------------------------------------------
    // _fix_incomplete_tool_context
    // ------------------------------------------------------------------

    /**
     * Repair incomplete tool-call history with minimal, rule-based replay.
     * <p>For each assistant tool_calls block, only the window before the next
     * UserMessage counts as the "immediate response" area. If a tool_call_id has
     * no ToolMessage in that window, insert one immediately after the assistant.
     * If a placeholder ToolMessage exists and a later real ToolMessage with the
     * same tool_call_id exists, replace the placeholder in-place with the real
     * ToolMessage and drop the later duplicate.
     *
     * @param ctx the callback context holding the tool-call history
     */
    @SuppressWarnings("unchecked")
    private void fixIncompleteToolContext(AgentCallbackContext ctx) {
        try {
            ModelContext context = ctx.getContext();
            if (context == null) {
                return;
            }
            List<BaseMessage> messages = context.getMessages();

            // Defensive normalization: ensure tools have a parameters map.
            if (ctx.getInputs() instanceof ModelCallInputs mci && mci.getTools() != null) {
                List<ToolInfo> tools = new ArrayList<>();
                for (Object tool : mci.getTools()) {
                    if (tool instanceof ToolInfo info) {
                        tools.add(info);
                    }
                }
                {
                    for (ToolInfo tool : tools) {
                        Map<String, Object> params = tool.getParameters();
                        if (params == null) {
                            Map<String, Object> p = new LinkedHashMap<>();
                            p.put("type", "object");
                            p.put("properties", new LinkedHashMap<>());
                            tool.setParameters(p);
                        } else if (!params.containsKey("type")) {
                            params.put("type", "object");
                        }
                    }
                }
            }
            injectToolCallGoalSchema(ctx);

            if (messages.isEmpty()) {
                return;
            }

            // Normalize malformed tool-call argument JSON on replayed history.
            for (BaseMessage m : messages) {
                if (!(m instanceof AssistantMessage am)) {
                    continue;
                }
                List<ToolCall> toolCalls = am.getToolCalls();
                if (toolCalls == null || toolCalls.isEmpty()) {
                    continue;
                }
                for (ToolCall tc : toolCalls) {
                    Object raw = tc.getArguments();
                    if (!(raw instanceof String) || ((String) raw).strip().isEmpty()) {
                        continue;
                    }
                    String normalized = ensureJsonArguments(raw);
                    if (!normalized.equals(raw)) {
                        tc.setArguments(normalized);
                    }
                }
            }

            Map<String, String> placeholdersById = toolInterruptPlaceholdersById(messages);
            Map<String, String> toolNamesById = toolCallNamesById(messages);

            Map<String, ToolMessage> realToolMessagesById = new LinkedHashMap<>();
            for (BaseMessage message : messages) {
                if (!(message instanceof ToolMessage tm)) {
                    continue;
                }
                String toolCallId = tm.getToolCallId();
                if (toolCallId == null) {
                    toolCallId = "";
                }
                if (!toolCallId.isEmpty()
                        && !realToolMessagesById.containsKey(toolCallId)
                        && !isToolInterruptPlaceholder(message, placeholdersById, toolNamesById)) {
                    realToolMessagesById.put(toolCallId, tm);
                }
            }

            List<BaseMessage> rebuiltMessages = new ArrayList<>();
            boolean isChanged = false;
            int inserted = 0;
            int removedOrphan = 0;
            int removedDuplicate = 0;
            int replacedPlaceholder = 0;
            Set<String> consumedRealIds = new HashSet<>();
            int idx = 0;

            while (idx < messages.size()) {
                BaseMessage message = messages.get(idx);

                if (message instanceof ToolMessage) {
                    removedOrphan++;
                    isChanged = true;
                    idx++;
                    continue;
                }

                rebuiltMessages.add(message);

                if (!(message instanceof AssistantMessage am)
                        || am.getToolCalls() == null || am.getToolCalls().isEmpty()) {
                    idx++;
                    continue;
                }

                List<Object> expected = new ArrayList<>();
                Set<String> expectedIds = new LinkedHashSet<>();
                for (ToolCall toolCall : am.getToolCalls()) {
                    String tcid = toolCallId(toolCall);
                    if (!tcid.isEmpty() && expectedIds.add(tcid)) {
                        expected.add(toolCall);
                    }
                }

                Set<String> seenIds = new HashSet<>();
                idx++;
                while (idx < messages.size() && messages.get(idx) instanceof ToolMessage) {
                    ToolMessage toolMessage = (ToolMessage) messages.get(idx);
                    String toolMessageId = String.valueOf(
                            toolMessage.getToolCallId() == null ? "" : toolMessage.getToolCallId());
                    if (!expectedIds.contains(toolMessageId)) {
                        isChanged = true;
                        removedOrphan++;
                        idx++;
                        continue;
                    }
                    if (seenIds.contains(toolMessageId)) {
                        isChanged = true;
                        removedDuplicate++;
                        idx++;
                        continue;
                    }

                    ToolMessage replacement = null;
                    if (isToolInterruptPlaceholder(toolMessage, placeholdersById, toolNamesById)
                            && realToolMessagesById.containsKey(toolMessageId)
                            && realToolMessagesById.get(toolMessageId) != toolMessage) {
                        replacement = realToolMessagesById.get(toolMessageId);
                    }
                    if (replacement != null) {
                        rebuiltMessages.add(replacement);
                        consumedRealIds.add(toolMessageId);
                        replacedPlaceholder++;
                        isChanged = true;
                    } else {
                        rebuiltMessages.add(toolMessage);
                    }
                    seenIds.add(toolMessageId);
                    idx++;
                }

                for (Object tcObj : expected) {
                    String tcid = toolCallId(tcObj);
                    if (seenIds.contains(tcid)) {
                        continue;
                    }
                    ToolMessage replacement = realToolMessagesById.get(tcid);
                    if (replacement != null) {
                        rebuiltMessages.add(replacement);
                        consumedRealIds.add(tcid);
                    } else {
                        rebuiltMessages.add(new ToolMessage(
                                toolInterruptedMessage(toolCallName(tcObj)), tcid));
                    }
                    inserted++;
                    isChanged = true;
                }
            }

            if (!isChanged) {
                return;
            }

            context.popMessages(messages.size(), true);
            context.addMessages(rebuiltMessages);

            int repairCount = inserted + removedOrphan + removedDuplicate + replacedPlaceholder;
            if (repairCount > 0) {
                LOG.info("Repaired tool message context: inserted={} orphan_removed={} "
                                + "duplicate_removed={} placeholder_replaced={}",
                        inserted, removedOrphan, removedDuplicate, replacedPlaceholder);
            }
        } catch (Exception e) {
            LOG.warn("Failed to fix incomplete tool context: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Reflection / stub helpers
    // ------------------------------------------------------------------

    private static boolean hasField(Object obj, String name) {
        if (obj == null) {
            return false;
        }
        try {
            obj.getClass().getDeclaredField(name);
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    private static Object getAttribute(Object obj, String name) {
        if (obj == null || name == null) {
            return null;
        }
        // Try field first.
        try {
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(obj);
        } catch (NoSuchFieldException e) {
            // fall through to getter
        } catch (IllegalAccessException e) {
            return null;
        }
        // Try getter methods: getXxx, isXxx, then the bare name.
        String[] candidates = {
                "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1),
                "is" + Character.toUpperCase(name.charAt(0)) + name.substring(1),
                name
        };
        for (String candidate : candidates) {
            try {
                var m = obj.getClass().getMethod(candidate);
                m.setAccessible(true);
                return m.invoke(obj);
            } catch (NoSuchMethodException e) {
                // try next candidate
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(Object obj) {
        if (obj instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) obj);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (var f : obj.getClass().getDeclaredFields()) {
            try {
                f.setAccessible(true);
                result.put(f.getName(), f.get(obj));
            } catch (Exception ignored) {
                // skip
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> original) {
        try {
            String json = MAPPER.writeValueAsString(original);
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            // Fallback: shallow copy
            return new LinkedHashMap<>(original);
        }
    }

    /**
     * Attempt a Pydantic-style {@code model_copy(update={"parameters": cloned})}
     * for non-ToolInfo tool objects via reflection.
     *
     * @param tool the tool object to copy
     * @param cloned the parameters to put into the copy
     * @return a copy of {@code tool} with its {@code parameters} replaced, or {@code null}
     */
    private static Object modelCopyWithParameters(Object tool, Map<String, Object> cloned) {
        try {
            var mc = tool.getClass().getMethod("model_copy");
            mc.setAccessible(true);
            Object copy = mc.invoke(tool);
            var sp = copy.getClass().getMethod("setParameters", Map.class);
            sp.setAccessible(true);
            sp.invoke(copy, cloned);
            return copy;
        } catch (NoSuchMethodException e) {
            return null;
        } catch (Exception e) {
            LOG.debug("[StreamEventRail] model_copy fallback failed for {}", tool.getClass(), e);
            return null;
        }
    }

    /**
     * Convert a list of interaction outputs to an {@code ask_user_question} payload.
     * <p>TODO(jiuwenswarm): the Python {@code convert_interactions_to_ask_user_question}
     * helper in {@code interrupt_helpers} is not yet translated. This stub returns
     * {@code null} so the ask_user interrupt path is inert until the helper lands.
     *
     * @param stateOutputs the outputs of the interactions
     * @return the {@code ask_user_question} payload, {@code null} until the helper is translated
     */
    private static Map<String, Object> convertInteractionsToAskUserQuestion(
            List<Map<String, Object>> stateOutputs) {
        LOG.warn("[StreamEventRail] convertInteractionsToAskUserQuestion not yet translated; "
                + "returning null (stateOutputs size={})",
                stateOutputs == null ? 0 : stateOutputs.size());
        return null;
    }

    /**
     * Set the shell session id for the duration of an invoke.
     * <p>TODO(jiuwenswarm): wire {@code openjiuwen.core.sys_operation.shell_process_registry}
     * once translated. Returns {@code null} (no token) for now.
     *
     * @param sessionId the shell session id to set
     * @return the token that restores the previous id, {@code null} when nothing is set
     */
    private static Object setShellSessionId(String sessionId) {
        LOG.debug("[StreamEventRail] set_shell_session_id stub for session={}", sessionId);
        return null;
    }

    /**
     * Reset the shell session id previously set via {@link #setShellSessionId}.
     *
     * @param token the token returned by {@link #setShellSessionId}
     */
    private static void resetShellSessionId(Object token) {
        LOG.debug("[StreamEventRail] reset_shell_session_id stub for token={}", token);
    }

    /**
     * Kill shell processes for a session tree.
     * <p>TODO(jiuwenswarm): wire
     * {@code openjiuwen.core.sys_operation.shell_process_registry.kill_shell_processes_for_session_tree}
     * once translated. Returns {@code null} (no kills) for now.
     *
     * @param sid the id of the session tree
     * @return the number of processes killed, {@code null} until the registry is translated
     */
    private static Integer killShellProcessesForSessionTree(String sid) {
        LOG.debug("[StreamEventRail] kill_shell_processes_for_session_tree stub for session={}", sid);
        return null;
    }

    // ------------------------------------------------------------------
    // Inner classes
    // ------------------------------------------------------------------

    /**
     * A simple pause gate built on a {@link CountDownLatch}.
     *
     * <p>Replaces Python's {@code asyncio.Event}. When closed (paused), a fresh
     * latch is installed and {@link #await()} blocks until {@link #open()} is
     * called. When open (unpaused), {@link #await()} returns immediately.
     */
    private static final class PauseGate {
        private final AtomicReference<CountDownLatch> ref = new AtomicReference<>(new CountDownLatch(0));

        void open() {
            ref.set(new CountDownLatch(0));
        }

        void close() {
            ref.set(new CountDownLatch(1));
        }

        void await() {
            try {
                ref.get().await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Thrown when an abort is requested at a pause checkpoint.
     *
     * <p>Mirrors Python's {@code asyncio.CancelledError} raised in
     * {@code before_model_call} / {@code before_tool_call}.
     */
    public static final class CancellationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CancellationException(String message) {
            super(message);
        }
    }
}
