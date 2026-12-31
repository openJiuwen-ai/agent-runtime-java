/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One input entering the runtime.
 *
 * <p>A protocol adapter produces it from a wire request; a Java host constructs it directly. It
 * contains no protocol-specific type.
 *
 * @param agentId agent identifier, required
 * @param sessionId session identifier, required
 * @param messageId message identifier, required. A message that is submitted again with the same
 *     identifier is not executed twice
 * @param subject verified identity of the caller
 * @param content content parts in their original order
 * @param target object the input is addressed to; empty when not addressed
 * @param trigger what caused the input
 * @param metadata additional information, for example runtime bookkeeping keys
 * @since 0.1.6
 */
public record InboundMessage(String agentId, String sessionId, String messageId, TrustedSubject subject,
        List<ContentPart> content, Target target, Trigger trigger, Map<String, Object> metadata) {

    public InboundMessage {
        require(agentId, "agentId");
        require(sessionId, "sessionId");
        require(messageId, "messageId");
        if (subject == null) {
            throw new IllegalArgumentException("subject is required");
        }
        content = List.copyOf(new ArrayList<>(content == null ? List.of() : content));
        target = target == null ? Target.none() : target;
        trigger = trigger == null ? Trigger.USER_INPUT : trigger;
        metadata = Map.copyOf(new LinkedHashMap<>(metadata == null ? Map.of() : metadata));
    }

    /**
     * Creates a user input that is not addressed to any object.
     *
     * @param agentId identifier of the addressed agent
     * @param sessionId identifier of the conversation
     * @param messageId identifier of the input message
     * @param subject authenticated caller
     * @param content ordered parts of the user message
     * @return message with the user-input trigger
     */
    public static InboundMessage userInput(String agentId, String sessionId, String messageId, TrustedSubject subject,
            List<ContentPart> content) {
        return new InboundMessage(agentId, sessionId, messageId, subject, content, Target.none(), Trigger.USER_INPUT,
                Map.of());
    }

    /**
     * The concatenated text of all text parts.
     *
     * @return text parts joined in input order without separators
     */
    public String text() {
        StringBuilder builder = new StringBuilder();
        for (ContentPart part : content) {
            builder.append(part.asText());
        }
        return builder.toString();
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }
}
