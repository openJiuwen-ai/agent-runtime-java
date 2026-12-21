/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import com.google.gson.JsonParser;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.ContentTypeNotSupportedError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** All A2A transformations are stateless. Task metadata is the sole persisted goal binding. */
public final class A2aTaskMapper {
    public static final String RUNTIME = "openjiuwen.runtime";
    private static final Set<String> REPLY_KEYS = Set.of("purpose", "interactionId", "operationId");
    private static final List<String> MODES = List.of("text/plain");

    private A2aTaskMapper() {
    }

    public static AgentCard card(String agent, String baseUrl) {
        return AgentCard.builder().name(agent).description("Runtime agent " + agent).version("1.0")
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", baseUrl + "/" + agent)))
                .capabilities(new AgentCapabilities(true, false, false, null))
                .defaultInputModes(MODES).defaultOutputModes(MODES).skills(List.of()).build();
    }

    /** Validate before SDK initMessageSend can append to history. */
    public static void validate(MessageSendParams params, Task previous, boolean directedReplies) {
        Message message = params.message();
        if (message.role() != Message.Role.ROLE_USER || message.messageId().isBlank()
                || message.contextId() != null && message.contextId().isBlank()
                || params.tenant() != null || params.metadata() != null && !params.metadata().isEmpty()) {
            throw new InvalidParamsError();
        }
        if (params.configuration() != null) {
            var options = params.configuration();
            if (options.taskPushNotificationConfig() != null) {
                throw new UnsupportedOperationError();
            }
            if (options.acceptedOutputModes() != null && !options.acceptedOutputModes().isEmpty()
                    && options.acceptedOutputModes().stream().noneMatch(MODES::contains)) {
                throw new ContentTypeNotSupportedError();
            }
        }
        if (message.extensions() != null && !message.extensions().isEmpty()
                || message.referenceTaskIds() != null && !message.referenceTaskIds().isEmpty()) {
            throw new UnsupportedOperationError();
        }
        for (var part : message.parts()) {
            if (!(part instanceof TextPart text) || text.text().isBlank()
                    || text.metadata() != null && !text.metadata().isEmpty()) {
                throw new ContentTypeNotSupportedError();
            }
        }
        Map<String, Object> meta = message.metadata() == null ? Map.of() : message.metadata();
        if (!REPLY_KEYS.containsAll(meta.keySet())) {
            throw new InvalidParamsError("Unsupported message metadata");
        }
        if (previous != null && (previous.status().state().isFinal()
                || message.contextId() != null && !message.contextId().equals(previous.contextId())
                || !previous.id().equals(message.taskId()) || binding(previous).goalId() == null)) {
            throw new InvalidParamsError("Task cannot accept this input");
        }
        // The existing send or its background observer still owns a working task.
        if (previous != null && previous.status().state() != TaskState.TASK_STATE_INPUT_REQUIRED) {
            throw new UnsupportedOperationError(null, "Task is not waiting for input. Read GetTask", null);
        }
        if (!meta.isEmpty()) {
            if (!directedReplies) {
                throw new UnsupportedOperationError();
            }
            if (previous == null || previous.status().message() == null || !"reply".equals(meta.get("purpose"))
                    || !(meta.get("interactionId") instanceof String id) || id.isBlank()
                    || !id.equals(binding(previous).interactionId())
                    || meta.containsKey("operationId") && (!(meta.get("operationId") instanceof String operation)
                            || operation.isBlank() || !operation.equals(binding(previous).operationId()))) {
                throw new InvalidParamsError("Reply no longer matches the pending interaction");
            }
        }
    }

    static InboundMessage inbound(String agent, String session, TrustedSubject subject, Message message, Task stored) {
        boolean reply = message.metadata() != null && "reply".equals(message.metadata().get("purpose"));
        Target linked = binding(stored);
        Target target = reply ? linked : linked.goalId() == null ? Target.none() : Target.goal(linked.goalId());
        List<ContentPart> content = message.parts().stream().map(part ->
                ContentPart.text(((TextPart) part).text())).toList();
        return new InboundMessage(agent, session, message.messageId(), subject, content, target,
                Trigger.USER_INPUT, reply ? Map.of("purpose", "reply") : Map.of());
    }

    public static Target binding(Task task) {
        if (task != null && task.metadata() != null && task.metadata().get(RUNTIME) instanceof Map<?, ?> fields) {
            return new Target(text(fields, "goalId"), null, text(fields, "interactionId"), text(fields, "operationId"));
        }
        return Target.none();
    }

    static TaskStatusUpdateEvent status(String id, String session, TaskState state, Target target, String text) {
        Message message = text == null ? null : Message.builder().role(Message.Role.ROLE_AGENT)
                .messageId(UUID.randomUUID().toString()).taskId(id).contextId(session).parts(new TextPart(text)).build();
        Map<String, Object> association = new LinkedHashMap<>();
        if (target.goalId() != null) {
            association.put("goalId", target.goalId());
            if (state == TaskState.TASK_STATE_INPUT_REQUIRED && target.interactionId() != null) {
                association.put("interactionId", target.interactionId());
                if (target.operationId() != null) {
                    association.put("operationId", target.operationId());
                }
            }
        }
        return new TaskStatusUpdateEvent(id, new TaskStatus(state, message, null), session,
                Map.of(RUNTIME, Map.copyOf(association)));
    }

    static TaskArtifactUpdateEvent artifact(String id, String session, String type, String text) {
        Artifact artifact = Artifact.builder().artifactId(UUID.randomUUID().toString())
                .name(type).parts(new TextPart(text)).build();
        return new TaskArtifactUpdateEvent(id, artifact, session, false, true, null);
    }

    static String displayText(Object payload) {
        if (payload instanceof String value) {
            return value;
        }
        if (payload instanceof Map<?, ?> map && ("message".equals(map.get("event"))
                || "final_answer_chunk".equals(map.get("event")))) {
            return text(map, "content");
        }
        return null;
    }

    static String answer(Object value) {
        for (int level = 0; level < 8; level++) {
            if (value instanceof Map<?, ?> map) {
                value = map.containsKey("output") ? map.get("output") : map.get("payload");
            } else if (value instanceof String text) {
                if (!text.stripLeading().startsWith("{")) {
                    return text;
                }
                try {
                    var output = JsonParser.parseString(text).getAsJsonObject().get("output");
                    if (output == null || !output.isJsonPrimitive() || !output.getAsJsonPrimitive().isString()) {
                        return null;
                    }
                    value = output.getAsString();
                } catch (com.google.gson.JsonParseException invalid) {
                    return text;
                }
            } else {
                return null;
            }
        }
        return null;
    }

    static String text(Map<?, ?> fields, String... keys) {
        for (String key : keys) {
            if (fields.get(key) instanceof String value && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
