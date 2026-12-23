/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.customrest;

import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.GoalStateChange;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InboundRequest;
import com.openjiuwen.service.spec.engine.OutboundFrame;
import com.openjiuwen.service.spec.engine.OutboundResponse;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.ProtocolAdapter;
import com.openjiuwen.service.spec.engine.ProtocolDecodeException;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.ReceiptStatus;
import com.openjiuwen.service.spec.engine.RunResult;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Custom REST protocol as a plugin over the protocol-neutral message model.
 *
 * <p>It keeps the wire format the front end uses today, so that a client needs no change. Unlike
 * the earlier bridge, it never goes through A2A: the request becomes an {@link InboundMessage}
 * and the output events become response frames directly.
 *
 * <p>Request: {@code POST /v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}}
 * with the JSON body {@code {"input":{"query":"..."},"stream":true}}.
 *
 * <p>Response envelope, for streaming frames and for the synchronous response:
 * {@code {"success":true,"agent_id":"...","conversation_id":"...","output":"","error":"",
 * "execution_time":"","custom_rsp_data":{...}}}.
 *
 * @since 0.1.6
 */
public final class CustomRestProtocolAdapter implements ProtocolAdapter {

    /** Name of the protocol. */
    public static final String PROTOCOL = "custom-rest";

    /** Route of the entry point, in the form the network layer matches. */
    public static final String ROUTE = "/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}";

    private static final String KEY_BODY = "body";
    private static final String KEY_HEADERS = "headers";
    private static final String KEY_QUERY = "query";
    private static final String KEY_PATH_VARIABLES = "path_variables";
    private static final String KEY_INPUT = "input";

    /** Body key of a request that controls the goals of a conversation. */
    private static final String KEY_CONTROL = "edp.control";

    /** Controls the existing front end sends. */
    private static final java.util.Set<String> CONTROL_ACTIONS = java.util.Set.of("pause", "cancel", "resume");
    private static final String KEY_QUERY_TEXT = "query";
    private static final String KEY_STREAM = "stream";
    private static final String KEY_MESSAGE_ID = "message_id";
    private static final String KEY_GOAL_ID = "goal_id";
    private static final String HEADER_USER = "x-user-id";
    private static final String HEADER_SPACE = "x-space-id";
    private static final String HEADER_TENANT = "x-tenant-id";
    private static final String DEFAULT_USER = "anonymous";
    private static final String DEFAULT_SPACE = "default";
    private static final String EVENT_END = "end";
    private static final String EVENT_MESSAGE = "message";
    private static final String EVENT_FINAL = "final_answer_chunk";
    private static final String EVENT_INTERRUPT = "interrupt_start";
    private static final String EVENT_ERROR = "error";
    private static final String FIELD_EVENT = "event";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_DATA = "data";
    private static final String FIELD_SUCCESS = "success";
    private static final String FIELD_AGENT_ID = "agent_id";
    private static final String FIELD_CONVERSATION_ID = "conversation_id";
    private static final String FIELD_OUTPUT = "output";
    private static final String FIELD_ERROR = "error";
    private static final String FIELD_EXECUTION_TIME = "execution_time";
    private static final String FIELD_GOAL_ID = "goal_id";

    /** Event of a goal that was just created. */
    private static final String EVENT_GOAL_CREATED = "goal_created";

    /** Event of a goal that waits for the user or for a remote result. */
    private static final String EVENT_GOAL_WAITING = "goal_waiting";

    /** Event of a goal that the agent put aside. */
    private static final String EVENT_GOAL_SUSPENDED = "goal_suspended";

    /** Event of a goal that is worked on again. */
    private static final String EVENT_GOAL_RESUMED = "goal_resumed";

    /** Event of a goal that ended. */
    private static final String EVENT_GOAL_CLOSED = "goal_closed";

    /** Event the existing front end knows for a remote capability that needs the user to answer. */
    public static final String EVENT_TASK_INPUT_REQUIRED = "task_input_required";

    /** Event that asks the user which goal an input belongs to. */
    private static final String EVENT_GOAL_CLARIFICATION = "goal_clarification";
    private static final String FIELD_CUSTOM = "custom_rsp_data";
    private static final String FIELD_MESSAGE = "message";
    private static final String FIELD_INTERRUPT_ID = "interrupt_id";
    private static final String FIELD_TOOL_CALL_ID = "toolCallId";
    private static final String FIELD_TOOL = "tool";
    private static final String FIELD_TOOL_NAME = "toolName";

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    private static final int MAX_UNWRAP = 4;

    /** Events the agent emits for its own bookkeeping. */
    private static final java.util.Set<String> INTERNAL_EVENTS = java.util.Set.of("controller_output", "tool_output",
            "answer", "tool_call", "llm_output", "llm_reasoning");

    /** Events of the staged agent that are addressed to the user. */
    private static final java.util.Set<String> PUBLIC_AGENT_EVENTS = java.util.Set.of("pause_requested",
            "service_lead_out",
            "think_chunk", "think_end", "todolist_start", "todolist_item", "todolist_end", "todo_start",
            "todo_end", "todo_skipped", "todo_blocked", "final_answer_chunk", "interrupt_start", "end");

    private final ObjectMapper mapper;

    /** Creates an adapter with its own JSON mapper. */
    public CustomRestProtocolAdapter() {
        this(new ObjectMapper());
    }

    /**
     * Creates an adapter that uses the given JSON mapper.
     *
     * @param mapper JSON mapper; must be thread-safe after configuration
     */
    public CustomRestProtocolAdapter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public InboundMessage decode(InboundRequest request) {
        Map<String, Object> body = readBody(request.body());
        if (body.get(KEY_CONTROL) instanceof Map<?, ?> control) {
            return controlOf(request, body, control);
        }
        Object input = body.get(KEY_INPUT);
        String text = input instanceof String textValue ? textValue
                : input instanceof Map<?, ?> map ? queryOf(map) : null;
        if (text == null || text.isBlank()) {
            throw new ProtocolDecodeException("input.query is required");
        }
        List<ContentPart> parts = new ArrayList<>();
        parts.add(ContentPart.text(text));
        if (input instanceof Map<?, ?> map && !map.isEmpty()) {
            parts.add(new ContentPart("data", Map.of(KEY_INPUT, toStringKeys(map))));
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(KEY_BODY, body);
        metadata.put(KEY_HEADERS, flatten(request.headers()));
        metadata.put(KEY_QUERY, flatten(request.queryParams()));
        metadata.put(KEY_PATH_VARIABLES, request.pathParams());
        return new InboundMessage(request.agentId(), pathValue(request, "conversation_id"), messageId(body, request),
                request.subject(), parts, targetOf(body), Trigger.USER_INPUT, metadata);
    }

    /**
     * Reads a request that controls the goals of a conversation instead of saying something:
     * {@code {"edp.control":{"action":"pause"}}} or {@code {"edp.control":{"action":"cancel"}}}.
     *
     * <p>A goal_id names the target. Omit it only when the engine can select one goal.
     *
     * @param request the inbound request
     * @param body decoded body
     * @param control the control of the body
     * @return the message for the runtime engine
     */
    private InboundMessage controlOf(InboundRequest request, Map<String, Object> body, Map<?, ?> control) {
        String action = control.get("action") instanceof String text ? text.trim().toLowerCase(java.util.Locale.ROOT)
                : "";
        if (!CONTROL_ACTIONS.contains(action)) {
            throw new ProtocolDecodeException("edp.control.action must be one of " + CONTROL_ACTIONS);
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(KEY_BODY, body);
        metadata.put(KEY_HEADERS, flatten(request.headers()));
        metadata.put(KEY_QUERY, flatten(request.queryParams()));
        metadata.put(KEY_PATH_VARIABLES, request.pathParams());
        return new InboundMessage(request.agentId(), pathValue(request, "conversation_id"), messageId(body, request),
                request.subject(), List.of(ContentPart.text(action)), targetOf(body), Trigger.CONTROL, metadata);
    }

    /**
     * The frame that tells the caller that a control was taken, as the existing front end knows it.
     *
     * @param message the control message
     * @return the first frame of the response, or {@code null} when the control has no such frame
     */
    public static Map<String, Object> controlReceiptOf(InboundMessage message) {
        if (message.trigger() != Trigger.CONTROL || !"pause".equals(message.text())) {
            return null;
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put(FIELD_EVENT, "pause_requested");
        frame.put("code", "ACCEPTED");
        frame.put("content", "已登记暂停请求，将在当前任务的安全边界挂起。");
        return frame;
    }

    /**
     * Encodes the output events of one request as streaming frames.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param events output events of the request
     * @return one frame per event, each carrying the response envelope as JSON
     */
    public Flux<OutboundFrame> frames(String agentId, String conversationId, Flux<OutputEvent> events) {
        return frames(agentId, conversationId, null, events);
    }

    /**
     * Encodes the output events of one request as streaming frames, after a first frame that
     * stands for the request itself.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param first the frame to send before the events, or {@code null}
     * @param events output events of the request
     * @return one frame per event, each carrying the response envelope as JSON
     */
    public Flux<OutboundFrame> frames(String agentId, String conversationId, Map<String, Object> first,
            Flux<OutputEvent> events) {
        Flux<GoalFrame> stream = events.map(event -> new GoalFrame(event.goalId(), payloadOf(event)));
        if (first != null) {
            // The first event establishes admission. A rejected control has no receipt.
            stream = stream.switchOnFirst((signal, frames) -> {
                GoalFrame frame = signal.get();
                return frame == null || EVENT_ERROR.equals(frame.custom().get(FIELD_EVENT))
                        ? frames : frames.startWith(new GoalFrame(frame.goalId(), first));
            });
        }
        // A question of a remote capability reaches the front end as the event it knows, followed
        // by the interrupt that carries the answer back.
        return stream.flatMapIterable(frame -> framesOf(frame))
                .filter(frame -> !frame.custom().isEmpty())
                .map(frame -> OutboundFrame.of(write(envelope(agentId, conversationId, frame))));
    }

    @Override
    public Flux<OutboundFrame> encodeStream(Flux<OutputEvent> events) {
        return frames("", "", events);
    }

    @Override
    public OutboundResponse encodeResult(RunResult result) {
        Map<String, Object> custom = result.isSucceeded()
                ? Map.of(FIELD_EVENT, EVENT_FINAL, FIELD_CONTENT, String.valueOf(result.result() == null ? ""
                        : result.result()))
                : Map.of(FIELD_EVENT, EVENT_ERROR, FIELD_CONTENT, result.error() == null ? "" : result.error().message());
        return OutboundResponse.of(200, write(envelope("", "", new GoalFrame(null, custom))));
    }

    /**
     * Encodes a final text as a synchronous response.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param text the final text
     * @return the response
     */
    public OutboundResponse encodeText(String agentId, String conversationId, String text) {
        return encodeText(agentId, conversationId, null, text);
    }

    /**
     * Encodes a final text as a synchronous response, naming the goal it belongs to.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param goalId goal the answer belongs to; {@code null} when it belongs to none
     * @param text the final text
     * @return the response
     */
    public OutboundResponse encodeText(String agentId, String conversationId, String goalId, String text) {
        return encodeText(agentId, conversationId, goalId, text, null);
    }

    /**
     * Encodes a final text as a synchronous response, with the frame that stands for the request.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param goalId goal the answer belongs to; {@code null} when it belongs to none
     * @param text the final text
     * @param receipt the frame of the request itself, such as the receipt of a control; may be
     *     {@code null}
     * @return the response
     */
    public OutboundResponse encodeText(String agentId, String conversationId, String goalId, String text,
            Map<String, Object> receipt) {
        Map<String, Object> custom = new LinkedHashMap<>();
        if (receipt != null) {
            // The response is the receipt of the control, as the existing front end reads it.
            custom.putAll(receipt);
            custom.put(FIELD_CONTENT, text);
        } else {
            custom.put(FIELD_EVENT, EVENT_FINAL);
            custom.put(FIELD_CONTENT, text);
        }
        Map<String, Object> envelope = envelope(agentId, conversationId, new GoalFrame(goalId, custom));
        envelope.put(FIELD_OUTPUT, text);
        return OutboundResponse.of(200, write(envelope));
    }

    @Override
    public OutboundResponse encodeError(RuntimeError error) {
        Map<String, Object> envelope = envelope("", "", new GoalFrame(null,
                Map.of(FIELD_EVENT, EVENT_ERROR, FIELD_CONTENT, error.message())));
        envelope.put(FIELD_SUCCESS, false);
        envelope.put(FIELD_ERROR, error.message());
        return OutboundResponse.of(200, write(envelope));
    }

    /**
     * Encodes a receipt as a response.
     *
     * @param agentId agent identifier
     * @param conversationId conversation identifier
     * @param receipt the receipt
     * @return the response
     */
    public OutboundResponse encodeReceipt(String agentId, String conversationId, Receipt receipt) {
        boolean accepted = receipt.status() == ReceiptStatus.ACCEPTED;
        Map<String, Object> envelope = envelope(agentId, conversationId, new GoalFrame(null, Map.of()));
        if (!accepted) {
            envelope.put(FIELD_SUCCESS, false);
            envelope.put(FIELD_ERROR, receipt.reason() == null ? "rejected" : receipt.reason());
        }
        return OutboundResponse.of(200, write(envelope));
    }

    private static Map<String, Object> payloadOf(OutputEvent event) {
        return switch (event.type()) {
            case MESSAGE -> messageOf(event.payload());
            case ARTIFACT -> Map.of(FIELD_EVENT, "artifact", FIELD_CONTENT, String.valueOf(event.payload()));
            case INTERACTION_REQUIRED -> interruptOf(event.payload());
            case RESULT -> answerOf(event.payload()).isEmpty() ? Map.of()
                    : Map.of(FIELD_EVENT, EVENT_FINAL, FIELD_CONTENT, answerOf(event.payload()));
            case ERROR -> Map.of(FIELD_EVENT, EVENT_ERROR, FIELD_CONTENT,
                    event.payload() instanceof RuntimeError error ? error.message() : String.valueOf(event.payload()));
            case RUN_STATE -> event.payload() instanceof RunState state && state.isFinal()
                    ? Map.of(FIELD_EVENT, EVENT_END, FIELD_DATA, Map.of()) : Map.of();
            case GOAL_STATE -> event.payload() instanceof GoalStateChange change ? goalEventOf(change) : Map.of();
            case CLARIFICATION_REQUIRED -> event.payload() instanceof Clarification question
                    ? clarificationOf(question) : Map.of();
            case REMOTE_CALL -> Map.of();
            default -> event.payload() instanceof Map<?, ?> map ? agentEventOf(map)
                    : Map.of(FIELD_EVENT, EVENT_MESSAGE, FIELD_CONTENT, String.valueOf(event.payload()));
        };
    }

    /**
     * Names a custom agent event for the user, or hides it when it is for the agent's own bookkeeping.
     *
     * <p>Some agent events carry their name in the {@code type} or {@code event} field of the stream item
     * itself, with the content in a wrapped {@code payload}. Such an item has no inner event name, so it
     * must be checked before the payload is unwrapped.
     *
     * @param raw the stream item of the agent
     * @return the frame, or an empty map to hide the event
     */
    private static Map<String, Object> agentEventOf(Map<?, ?> raw) {
        String outerName = String.valueOf(raw.containsKey(FIELD_EVENT) ? raw.get(FIELD_EVENT) : raw.get("type"));
        if (INTERNAL_EVENTS.contains(outerName)) {
            // Events the agent uses for its own bookkeeping are not shown to the user.
            return Map.of();
        }
        if (PUBLIC_AGENT_EVENTS.contains(outerName)) {
            Map<String, Object> named = new LinkedHashMap<>(unwrap(raw));
            named.put(FIELD_EVENT, outerName);
            return named;
        }
        return unwrap(raw);
    }

    /**
     * Returns the text of a final result.
     *
     * <p>The agent returns its result in a nested structure. The business answer of the staged
     * flow is the {@code output} field of a {@code success/status/output} object, which itself is
     * the {@code output} field of the answer. This method finds that text.
     *
     * @param payload the payload of the result event
     * @return the answer text, or an empty string when there is none
     */
    public static String answerOf(Object payload) {
        String output = payload instanceof CharSequence text ? text.toString() : outputOf(payload, 0);
        if (output == null) {
            return payload == null || payload instanceof Map<?, ?> ? "" : payload.toString();
        }
        // The answer may be wrapped more than once: a business result inside a result.
        for (int depth = 0; depth < MAX_UNWRAP; depth++) {
            Map<String, Object> parsed = parseObject(output);
            if (parsed == null || !(parsed.get(FIELD_OUTPUT) instanceof String inner)) {
                return output;
            }
            output = inner;
        }
        return output;
    }

    /** Parses a JSON object, or returns {@code null} when the text is not one. */
    private static Map<String, Object> parseObject(String text) {
        if (!text.trim().startsWith("{")) {
            return null;
        }
        try {
            return MAPPER.readValue(text, new TypeReference<Map<String, Object>>() {
            });
        } catch (java.io.IOException exception) {
            return null;
        }
    }

    /** Finds the first {@code output} text in a nested result, looking at most three levels deep. */
    private static String outputOf(Object value, int depth) {
        if (!(value instanceof Map<?, ?> map) || depth > 3) {
            return null;
        }
        Object output = map.get(FIELD_OUTPUT);
        if (output instanceof String text && !text.isBlank()) {
            return text;
        }
        for (Object nested : map.values()) {
            String found = outputOf(nested, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Custom events of the agent arrive wrapped: {@code {type: custom, payload: {event: ...}}}. */
    private static Map<String, Object> unwrap(Map<?, ?> map) {
        return map.get("payload") instanceof Map<?, ?> inner ? toStringKeys(inner) : toStringKeys(map);
    }

    private static Map<String, Object> messageOf(Object payload) {
        if (!(payload instanceof Map<?, ?> raw)) {
            return Map.of(FIELD_EVENT, EVENT_MESSAGE, FIELD_CONTENT, String.valueOf(payload));
        }
        // Some agent events carry their name in the type field of the outer stream item. Only
        // events meant for the user are named this way; the others stay internal.
        if (raw.get("type") instanceof String outer && PUBLIC_AGENT_EVENTS.contains(outer)) {
            Map<String, Object> inner = unwrap(raw);
            Map<String, Object> named = new LinkedHashMap<>(inner);
            named.put(FIELD_EVENT, outer);
            return named;
        }
        Map<String, Object> flat = unwrap(raw);
        // The name is in the event field, or in the type field when the item has no event field.
        String name = flat.containsKey(FIELD_EVENT) ? String.valueOf(flat.get(FIELD_EVENT))
                : String.valueOf(flat.get("type"));
        if (INTERNAL_EVENTS.contains(name)) {
            // Events the agent uses for its own bookkeeping are not shown to the user.
            return Map.of();
        }
        if (flat.containsKey(FIELD_EVENT)) {
            return flat;
        }
        // Some agent events carry their name in the type field instead of an event field.
        if (flat.get("type") instanceof String kind && !"custom".equals(kind) && !kind.startsWith("llm_")) {
            Map<String, Object> named = new LinkedHashMap<>(flat);
            named.put(FIELD_EVENT, kind);
            return named;
        }
        // Raw model output and reasoning are not shown to the user.
        String type = String.valueOf(raw.get("type"));
        if (type.startsWith("llm_") || flat.containsKey(FIELD_DATA) == false && flat.isEmpty()) {
            return Map.of();
        }
        Object content = flat.get(FIELD_CONTENT);
        return Map.of(FIELD_EVENT, EVENT_MESSAGE, FIELD_CONTENT, content == null ? "" : String.valueOf(content));
    }

    private static Map<String, Object> interruptOf(Object payload) {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put(FIELD_EVENT, EVENT_INTERRUPT);
        if (payload instanceof Map<?, ?> map) {
            flat.putAll(toStringKeys(map));
            Object interruptId = flat.containsKey(FIELD_INTERRUPT_ID) ? flat.get(FIELD_INTERRUPT_ID)
                    : flat.get(FIELD_TOOL_CALL_ID);
            if (interruptId != null) {
                flat.put(FIELD_INTERRUPT_ID, interruptId);
            }
            rename(flat, FIELD_TOOL_NAME, FIELD_TOOL);
            flat.put(FIELD_CONTENT, flat.containsKey(FIELD_MESSAGE) ? flat.get(FIELD_MESSAGE) : "");
        } else {
            flat.put(FIELD_CONTENT, String.valueOf(payload));
        }
        return flat;
    }

    private static void rename(Map<String, Object> map, String from, String to) {
        if (map.containsKey(from) && !map.containsKey(to)) {
            map.put(to, map.remove(from));
        }
    }

    /** Splits what one event means for this protocol into the frames to send. */
    private static List<GoalFrame> framesOf(GoalFrame frame) {
        if ("interrupt_start".equals(frame.custom().get(FIELD_EVENT))
                && frame.custom().get("operationId") != null) {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put(FIELD_EVENT, EVENT_TASK_INPUT_REQUIRED);
            status.put(FIELD_CONTENT, frame.custom().get(FIELD_CONTENT));
            return List.of(new GoalFrame(frame.goalId(), status), frame);
        }
        return List.of(frame);
    }

    /** The frame to send, with the goal it belongs to. */
    private record GoalFrame(String goalId, Map<String, Object> custom) {
    }

    /**
     * Encodes the question that asks the user which goal an input belongs to.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param question the question with the goals to choose from
     * @return the response
     */
    public OutboundResponse encodeClarification(String agentId, String conversationId, Clarification question) {
        return OutboundResponse.of(200, write(envelope(agentId, conversationId,
                new GoalFrame(null, clarificationOf(question)))));
    }

    /**
     * Encodes the question the agent asks the user.
     *
     * @param agentId agent identifier for the envelope
     * @param conversationId conversation identifier for the envelope
     * @param goalId goal the question belongs to
     * @param request the question as the agent stated it
     * @return the response
     */
    public OutboundResponse encodeQuestion(String agentId, String conversationId, String goalId, Object request) {
        Map<String, Object> frame = interruptOf(request);
        return OutboundResponse.of(200, write(envelope(agentId, conversationId, new GoalFrame(goalId, frame))));
    }

    /** Names the event of a goal state for the user and keeps only what the user needs. */
    private static Map<String, Object> goalEventOf(GoalStateChange change) {
        Map<String, Object> frame = new LinkedHashMap<>();
        switch (change.kind()) {
            case CREATED -> {
                frame.put(FIELD_EVENT, EVENT_GOAL_CREATED);
                frame.put("description", change.description());
            }
            case WAITING -> {
                frame.put(FIELD_EVENT, EVENT_GOAL_WAITING);
                frame.put("wait_reason", change.waitReason());
            }
            case SUSPENDED -> {
                frame.put(FIELD_EVENT, EVENT_GOAL_SUSPENDED);
                frame.put("suspend_reason", change.suspendReason());
            }
            case RESUMED -> frame.put(FIELD_EVENT, EVENT_GOAL_RESUMED);
            case CLOSED -> {
                frame.put(FIELD_EVENT, EVENT_GOAL_CLOSED);
                frame.put("outcome", change.outcome());
                frame.put("close_reason", change.closeReason());
                if (change.conclusion() != null) {
                    frame.put("conclusion", change.conclusion());
                }
            }
            default -> {
                return Map.of();
            }
        }
        return frame;
    }

    /** Names the question that asks the user which goal an input belongs to. */
    private static Map<String, Object> clarificationOf(Clarification question) {
        List<Map<String, Object>> goals = new ArrayList<>();
        for (Clarification.Choice choice : question.goals()) {
            Map<String, Object> goal = new LinkedHashMap<>();
            goal.put(FIELD_GOAL_ID, choice.goalId());
            goal.put("description", choice.description());
            goals.add(goal);
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put(FIELD_EVENT, EVENT_GOAL_CLARIFICATION);
        frame.put("question", question.question());
        frame.put("goals", goals);
        return frame;
    }

    private static Map<String, Object> envelope(String agentId, String conversationId, GoalFrame frame) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(FIELD_SUCCESS, true);
        envelope.put(FIELD_AGENT_ID, agentId);
        envelope.put(FIELD_CONVERSATION_ID, conversationId);
        // Every frame names the goal it belongs to; empty when the frame belongs to no goal.
        envelope.put(FIELD_GOAL_ID, frame.goalId() == null ? "" : frame.goalId());
        envelope.put(FIELD_OUTPUT, "");
        envelope.put(FIELD_ERROR, "");
        envelope.put(FIELD_EXECUTION_TIME, "");
        envelope.put(FIELD_CUSTOM, frame.custom());
        return envelope;
    }

    private Map<String, Object> readBody(byte[] body) {
        if (body == null || body.length == 0) {
            throw new ProtocolDecodeException("a JSON body is required");
        }
        try {
            Map<String, Object> parsed = mapper.readValue(new String(body, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() {
                    });
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (java.io.IOException exception) {
            throw new ProtocolDecodeException("the body is not a valid JSON object", exception);
        }
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("the response could not be encoded", exception);
        }
    }

    private static String queryOf(Map<?, ?> input) {
        Object query = input.get(KEY_QUERY_TEXT);
        return query == null ? null : query instanceof String text ? text : String.valueOf(query);
    }

    private static String messageId(Map<String, Object> body, InboundRequest request) {
        Object configured = body.get(KEY_MESSAGE_ID);
        return configured instanceof String text && !text.isBlank() ? text : request.agentId() + '-' + UUID.randomUUID();
    }

    private static com.openjiuwen.service.spec.engine.Target targetOf(Map<String, Object> body) {
        Object goalId = body.get(KEY_GOAL_ID);
        if (!body.containsKey(KEY_GOAL_ID)) {
            return Target.none();
        }
        if (!(goalId instanceof String text) || text.isBlank()) {
            throw new ProtocolDecodeException("goal_id must be a non-empty string");
        }
        return Target.goal(text);
    }

    private static String pathValue(InboundRequest request, String name) {
        String value = request.pathParams().get(name);
        if (value == null || value.isBlank()) {
            throw new ProtocolDecodeException("path parameter " + name + " is required");
        }
        return value;
    }

    private static Map<String, String> flatten(Map<String, List<String>> source) {
        Map<String, String> flat = new LinkedHashMap<>();
        source.forEach((key, values) -> flat.put(key, values.isEmpty() ? "" : values.get(0)));
        return flat;
    }

    private static Map<String, Object> toStringKeys(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    private static String textOf(Object payload) {
        return payload == null ? "" : payload instanceof CharSequence ? payload.toString() : String.valueOf(payload);
    }

    /** Builds the verified identity from the request headers. */
    static TrustedSubject subjectOf(Map<String, List<String>> headers) {
        String user = headers.getOrDefault(HEADER_USER, List.of(DEFAULT_USER)).get(0);
        String space = headers.getOrDefault(HEADER_SPACE, List.of(DEFAULT_SPACE)).get(0);
        String tenant = headers.getOrDefault(HEADER_TENANT, List.of()).stream().findFirst().orElse(null);
        return new TrustedSubject(tenant, user, space);
    }
}
