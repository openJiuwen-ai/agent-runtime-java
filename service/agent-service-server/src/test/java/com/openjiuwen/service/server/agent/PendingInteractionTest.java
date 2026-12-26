/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;

import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Unit tests for the approval question the gateway relays to the user: the choices it offers and the way the
 * answers come back.
 */
class PendingInteractionTest {
    private static final PendingInteraction PENDING = new PendingInteraction("request-1", List.of("call-1"),
            "bash", "run the tests?");

    @Test
    void missingValuesAreReplacedByTheDefaults() {
        PendingInteraction pending = new PendingInteraction("request-1", null, "  ", null);
        assertEquals(List.of(), pending.toolCallIds());
        assertEquals("tool", pending.toolName());
        assertEquals("Permission approval required for tool: tool", pending.message());
        PendingInteraction named = new PendingInteraction("request-1", List.of("call-1"), "bash", null);
        assertEquals("Permission approval required for tool: bash", named.message());
    }

    @Test
    void theIdsAreFrozenAndADefensiveCopyIsTaken() {
        List<String> ids = new ArrayList<>(List.of("call-1"));
        PendingInteraction pending = new PendingInteraction("request-1", ids, "bash", "run the tests?");
        ids.add("call-2");
        assertEquals(List.of("call-1"), pending.toolCallIds());
        assertThrows(UnsupportedOperationException.class, () -> pending.toolCallIds().add("call-3"));
    }

    @Test
    void thePersonalEditionOffersTheFourReferenceActions() {
        List<?> options = options(PENDING.visibleEvent(false));

        assertEquals(List.of(HarnessPermissionRail.ALLOW_ONCE, HarnessPermissionRail.SESSION_ALLOW,
                HarnessPermissionRail.ALWAYS_ALLOW, HarnessPermissionRail.REJECT), values(options));
        // The front end shows the label and sends the value back; both are present on every option.
        for (Object option : options) {
            Map<?, ?> map = (Map<?, ?>) option;
            assertFalse(String.valueOf(map.get("label")).isBlank());
            assertFalse(String.valueOf(map.get("description")).isBlank());
        }
    }

    @Test
    void theEnterpriseEditionLeavesThePermanentChoiceOut() {
        List<?> options = options(PENDING.visibleEvent(true));

        assertEquals(List.of(HarnessPermissionRail.ALLOW_ONCE, HarnessPermissionRail.SESSION_ALLOW,
                HarnessPermissionRail.REJECT), values(options));
    }

    @Test
    void theEventCarriesTheToolAndTheCallsItIsAbout() {
        Map<String, Object> event = PENDING.visibleEvent(false);

        assertEquals("chat.ask_user_question", event.get("event_type"));
        assertEquals("permission_interrupt", event.get("source"));
        assertEquals("bash", event.get("tool_name"));
        assertEquals(List.of("call-1"), event.get("tool_call_ids"));
        Map<?, ?> question = (Map<?, ?>) ((List<?>) event.get("questions")).get(0);
        assertEquals("run the tests?", question.get("question"));
        assertEquals(false, question.get("multi_select"));
    }

    @Test
    void everyValueIsAnActionTheRailResolvesBackToItself() {
        // A value the rail does not resolve would refuse the call the user allowed.
        for (Object option : options(PENDING.visibleEvent(false))) {
            String value = String.valueOf(((Map<?, ?>) option).get("value"));
            assertEquals(value, HarnessPermissionRail.resolveAction(value));
        }
    }

    @Test
    void theAnswerIsResolvedToTheActionOfEveryCallOfTheApproval() {
        PendingInteraction pending = new PendingInteraction("request-1", List.of("call-1", "call-2"), "bash", "?");

        Map<String, Object> results = AgentServerHandler.approvalResults(pending,
                List.of(Map.of("selected_options", List.of("session_allow"))));

        assertEquals(Map.of("call-1", "session_allow", "call-2", "session_allow"), results);
    }

    @Test
    void anAnswerTheVocabularyDoesNotKnowRefusesTheCall() {
        // The two values the Java rail sent before the four actions existed still resolve.
        assertEquals(Map.of("call-1", "allow_once"), AgentServerHandler.approvalResults(PENDING,
                List.of(Map.of("selected_options", List.of("approve")))));
        assertEquals(Map.of("call-1", "reject"), AgentServerHandler.approvalResults(PENDING,
                List.of(Map.of("selected_options", List.of("later")))));
        assertEquals(Map.of("call-1", "reject"), AgentServerHandler.approvalResults(PENDING, List.of()));
        assertEquals(Map.of("call-1", "reject"), AgentServerHandler.approvalResults(PENDING, null));
    }

    @Test
    void aLabelSentInsteadOfAValueIsUnderstood() {
        // The TUI of the reference implementation sends the label; the vocabulary maps it to the action.
        assertEquals(Map.of("call-1", "always_allow"), AgentServerHandler.approvalResults(PENDING,
                List.of(Map.of("selected_options", List.of("永久记住")))));
    }

    private static List<?> options(Map<String, Object> event) {
        Map<?, ?> question = (Map<?, ?>) ((List<?>) event.get("questions")).get(0);
        return (List<?>) question.get("options");
    }

    private static List<String> values(List<?> options) {
        return options.stream().map(option -> String.valueOf(((Map<?, ?>) option).get("value"))).toList();
    }
}
