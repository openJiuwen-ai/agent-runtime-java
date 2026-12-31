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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * All A2A transformations are stateless. Task metadata is the sole persisted goal binding.
 *
 * @since 0.1.6
 */
public final class A2aTaskMapper {
    /**
     * Task metadata key reserved for the runtime binding.
     */
    public static final String RUNTIME = "openjiuwen.runtime";
    private static final List<String> MODES = List.of("text/plain");

    private A2aTaskMapper() {
    }

    /**
     * Builds the agent card for an advertised endpoint.
     *
     * @param agent identifier of the selected agent
     * @param baseUrl public address of the A2A endpoint
     * @return discovery card advertising the agent endpoint
     */
    public static AgentCard card(String agent, String baseUrl) {
        return AgentCard.builder().name(agent).description("Runtime agent " + agent).version("1.0")
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", baseUrl + "/" + agent)))
                .capabilities(new AgentCapabilities(true, false, false, null))
                .defaultInputModes(MODES).defaultOutputModes(MODES).skills(List.of()).build();
    }

    /**
     * Resolve session and target only from the authenticated request and its authorized snapshot.
     *
     * @param agent identifier of the selected agent
     * @param subject authenticated caller
     * @param params parameters of the A2A request
     * @param previous task snapshot used for admission, or {@code null} for a new task
     * @return engine input for a new or continued task
     */
    static InboundMessage inbound(String agent, TrustedSubject subject, MessageSendParams params, Task previous) {
        Message message = params.message();
        if (message.role() != Message.Role.ROLE_USER || message.messageId().isBlank()
                || message.contextId() != null && message.contextId().isBlank()) {
            throw new InvalidParamsError();
        }
        if (params.tenant() != null || params.metadata() != null && !params.metadata().isEmpty()) {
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
        if (previous != null && (previous.status().state().isFinal()
                || message.contextId() != null && !message.contextId().equals(previous.contextId())
                || !previous.id().equals(message.taskId()) || linked.goalId() == null)) {
            throw new InvalidParamsError("Task cannot accept this input");
        }
        if (message.metadata() != null && !message.metadata().isEmpty()) {
            throw new UnsupportedOperationError();
        }
        return new InboundMessage(agent, session == null ? UUID.randomUUID().toString() : session,
                message.messageId(), subject, content, previous == null ? Target.none() : Target.goal(linked.goalId()),
                Trigger.USER_INPUT, Map.of());
    }

    static Target binding(Task task) {
        if (task != null && task.metadata() != null && task.metadata().get(RUNTIME) instanceof Map<?, ?> fields) {
            return new Target(text(fields, "goalId"), null, text(fields, "interactionId"), text(fields, "operationId"));
        }
        return Target.none();
    }

    static TaskStatusUpdateEvent status(String id, String session, TaskState state, Target target, String text) {
        Message message = text == null ? null : Message.builder().role(Message.Role.ROLE_AGENT)
                .messageId(UUID.randomUUID().toString()).taskId(id).contextId(session).parts(new TextPart(text))
                        .build();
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

    static String text(Map<?, ?> fields, String... keys) {
        return Arrays.stream(keys).map(fields::get)
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(value -> !value.isBlank())
                .findFirst().orElse(null);
    }
}
