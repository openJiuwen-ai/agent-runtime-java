/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Unit tests for {@link InboundMessage}.
 *
 * @since 0.1.6
 */
class InboundMessageTest {

    private static final TrustedSubject SUBJECT = new TrustedSubject("tenant-1", "user-1", "space-1", null);

    @Test
    void constructor_blankAgentId_throws() {
        // Given + When + Then
        assertThatThrownBy(() -> InboundMessage.userInput(" ", "session-1", "message-1", SUBJECT, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("agentId");
    }

    @Test
    void constructor_nullCollections_defaultsToEmpty() {
        // Given
        InboundMessage message = new InboundMessage("agent-1", "session-1", "message-1", SUBJECT, null, null, null,
                null);

        // When + Then
        assertThat(message.content()).isEmpty();
        assertThat(message.target()).isEqualTo(Target.none());
        assertThat(message.trigger()).isEqualTo(Trigger.USER_INPUT);
        assertThat(message.metadata()).isEmpty();
    }

    @Test
    void text_mixedParts_concatenatesTextOnly() {
        // Given
        InboundMessage message = InboundMessage.userInput("agent-1", "session-1", "message-1", SUBJECT,
                List.of(ContentPart.text("book "), new ContentPart("data", Map.of("id", 7)), ContentPart.text("hotel")));

        // When
        String text = message.text();

        // Then
        assertThat(text).isEqualTo("book hotel");
    }

    @Test
    void userInput_noAddress_isUnaddressedUserInput() {
        // Given
        InboundMessage message = InboundMessage.userInput("agent-1", "session-1", "message-1", SUBJECT,
                List.of(ContentPart.text("hello")));

        // When + Then
        assertThat(message.target().isEmpty()).isTrue();
        assertThat(message.trigger()).isEqualTo(Trigger.USER_INPUT);
    }
}
