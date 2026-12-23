/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;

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

import java.util.ArrayList;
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

    /** Resolve session and target only from the authenticated request and its authorized snapshot. */
    static InboundMessage inbound(String agent, TrustedSubject subject, MessageSendParams params, Task previous) {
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
        List<ContentPart> content = new ArrayList<>();
        for (var part : message.parts()) {
            if (!(part instanceof TextPart text) || text.text().isBlank()
                    || text.metadata() != null && !text.metadata().isEmpty()) {
                throw new ContentTypeNotSupportedError();
            }
            content.add(ContentPart.text(text.text()));
        }
        String session = previous == null ? message.contextId() : previous.contextId();
        Target linked = binding(previous);
        Map<String, Object> meta = message.metadata() == null ? Map.of() : message.metadata();
        if (!REPLY_KEYS.containsAll(meta.keySet())) {
            throw new InvalidParamsError("Unsupported message metadata");
        }
        if (previous != null && (previous.status().state().isFinal()
                || message.contextId() != null && !message.contextId().equals(previous.contextId())
                || !previous.id().equals(message.taskId()) || linked.goalId() == null)) {
            throw new InvalidParamsError("Task cannot accept this input");
        }
        if (!meta.isEmpty()) {
            throw new UnsupportedOperationError();
        }
        return new InboundMessage(agent, session == null ? UUID.randomUUID().toString() : session,
                message.messageId(), subject, content, previous == null ? Target.none() : Target.goal(linked.goalId()),
                Trigger.USER_INPUT, Map.of());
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

    static String text(Map<?, ?> fields, String... keys) {
        for (String key : keys) {
            if (fields.get(key) instanceof String value && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
