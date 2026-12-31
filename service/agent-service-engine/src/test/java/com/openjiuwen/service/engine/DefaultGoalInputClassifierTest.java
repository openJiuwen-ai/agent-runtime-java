/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.GoalView;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.InputDecisionException;
import com.openjiuwen.service.spec.engine.SessionEntry;
import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalSummary;
import com.openjiuwen.service.spec.goal.GoalWaitReason;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for the answer of the model in {@link DefaultGoalInputClassifier}.
 *
 * @since 0.2.1
 */
class DefaultGoalInputClassifierTest {
    private static final GoalPlan PLAN = new GoalPlan(1, true, List.of());

    private static final GoalView HOTEL = view("goal-1", "预订上海的酒店", GoalStatus.WAITING,
            GoalWaitReason.USER_INPUT,
            "确认按此价格预订吗？");

    private static final GoalView FLIGHT = view("goal-2", "查询北京到上海的航班", GoalStatus.ACTIVE, null, null);

    @Test
    void controlsRequireAnExactGoalEvenWhenOnlyOneIsOpen() {
        InputDecision decision = DefaultGoalInputClassifier.parse("""
                {"action":"PAUSE","goalId":"goal-2"}
                """, List.of(HOTEL, FLIGHT));
        assertThat(decision.control()).isEqualTo(com.openjiuwen.service.spec.engine.ControlAction.PAUSE_GOAL);
        var suspended = view("goal-3", "订机票", GoalStatus.SUSPENDED, null, null);
        assertThat(DefaultGoalInputClassifier.parse("""
                {"action":"RESUME","goalId":"goal-3"}
                """, List.of(suspended)).control())
                        .isEqualTo(com.openjiuwen.service.spec.engine.ControlAction.RESUME_GOAL);
        assertThatThrownBy(() -> DefaultGoalInputClassifier.parse("""
                {"action":"CANCEL","goalId":"wrong"}
                """, List.of(HOTEL))).isInstanceOf(InputDecisionException.class);
    }

    @Test
    void parse_newGoal_usesTheDescriptionOfTheModel() {
        // When
        InputDecision decision = DefaultGoalInputClassifier.parse(
                "{\"action\":\"NEW\",\"goalId\":\"\",\"description\":\"预订下周三上海的酒店\"}", List.of(HOTEL));

        // Then
        assertThat(decision.isNewGoal()).isTrue();
        assertThat(decision.description()).isEqualTo("预订下周三上海的酒店");
    }

    @Test
    void parse_answerInCodeBlock_isRead() {
        InputDecision decision = DefaultGoalInputClassifier.parse(
                "```json\n{\"action\": \"CONTINUE\", \"goalId\": \"goal-1\"}\n```", List.of(HOTEL));

        assertThat(decision.goalId()).isEqualTo("goal-1");
        assertThat(decision.isModification()).isFalse();
    }

    @Test
    void parse_modify_namesTheGoalAndSaysItChanges() {
        InputDecision decision = DefaultGoalInputClassifier.parse(
                "{\"action\":\"modify\",\"goalId\":\"goal-2\",\"description\":\"\"}", List.of(HOTEL, FLIGHT));

        assertThat(decision.goalId()).isEqualTo("goal-2");
        assertThat(decision.isModification()).isTrue();
    }

    @Test
    void parse_clarify_offersTheOpenGoals() {
        InputDecision decision = DefaultGoalInputClassifier.parse(
                "{\"action\":\"CLARIFY\",\"description\":\"您指的是预订酒店还是查询航班？\"}", List.of(HOTEL, FLIGHT));

        assertThat(decision.isClarification()).isTrue();
        assertThat(decision.goalId()).isNull();
        assertThat(decision.clarification().question()).isEqualTo("您指的是预订酒店还是查询航班？");
        assertThat(decision.clarification().goals()).extracting(Clarification.Choice::goalId)
                .containsExactly("goal-1", "goal-2");
    }

    @Test
    void parse_unknownGoalWithSeveralGoals_asksTheUser() {
        // When
        InputDecision decision = DefaultGoalInputClassifier.parse("{\"action\":\"CONTINUE\",\"goalId\":\"task-2\"}",
                List.of(HOTEL, FLIGHT));

        // Then
        assertThat(decision.isClarification()).isTrue();
        assertThat(decision.clarification().question()).contains("回复编号", "预订上海的酒店", "查询北京到上海的航班");
        assertThat(decision.clarification().goals()).hasSize(2);
    }

    @Test
    void parse_unknownGoalWithOneGoal_thatGoalIsMeant() {
        InputDecision decision = DefaultGoalInputClassifier.parse("{\"action\":\"CONTINUE\",\"goalId\":\"task-2\"}",
                List.of(HOTEL));

        assertThat(decision.goalId()).isEqualTo("goal-1");
        assertThat(decision.isModification()).isFalse();
    }

    @Test
    void parse_newGoalWithoutDescription_rejected() {
        assertThatThrownBy(() -> DefaultGoalInputClassifier.parse("{\"action\":\"NEW\"}", List.of()))
                .isInstanceOf(InputDecisionException.class).hasMessageContaining("did not describe");
    }

    @Test
    void parse_notUsable_rejected() {
        assertThatThrownBy(() -> DefaultGoalInputClassifier.parse("I think this is a new goal", List.of()))
                .isInstanceOf(InputDecisionException.class);
        assertThatThrownBy(() -> DefaultGoalInputClassifier.parse("{\"action\":\"DELETE\"}", List.of()))
                .isInstanceOf(InputDecisionException.class).hasMessageContaining("unknown action");
    }

    @Test
    void userPart_showsGoalsQuestionsAndConversation() {
        // When
        String text = DefaultGoalInputClassifier.userPart("确认", List.of(HOTEL),
                List.of(new SessionEntry(Instant.EPOCH, "goal-1", true, "订酒店"),
                        new SessionEntry(Instant.EPOCH, "goal-1", false, "确认吗？")), Map.of());

        // Then
        assertThat(text).contains("goalId: goal-1").contains("预订上海的酒店").contains("正在等待用户答复")
                .contains("向用户提出的问题: 确认按此价格预订吗？").contains("1. 用户：订酒店")
                        .contains("2. 系统：确认吗？")
                .endsWith("最新输入：确认");
    }

    private static GoalView view(String goalId, String description, GoalStatus status, GoalWaitReason wait,
            String question) {
        GoalSummary summary = new GoalSummary(goalId, "session-1", "user-1", description, status, wait, null, null,
                Instant.EPOCH, null);
        return new GoalView(summary, new GoalExecutionView(goalId, "session-1", "agent-1", false, null, false,
                Instant.EPOCH), List.of(PLAN), question);
    }

    private static com.openjiuwen.service.spec.dto.ServeRequest request(String text) {
        com.openjiuwen.service.spec.dto.ServeRequest request = new com.openjiuwen.service.spec.dto.ServeRequest();
        request.setConversationId("session-1");
        request.setMessages(List.of(Map.of("role", "user", "content", text)));
        return request;
    }

    @Test
    void classify_modelAnswers_decisionIsBuiltAndGuidanceIsTold() {
        // Given
        StringBuilder told = new StringBuilder();
        DefaultGoalInputClassifier classifier = new DefaultGoalInputClassifier((system, user) -> {
            told.append(system);
            return "{\"action\":\"CONTINUE\",\"goalId\":\"goal-1\"}";
        }, "本智能体办理差旅事务");

        // When
        InputDecision decision = classifier.classify(new InputContext(
                request("确认"), List.of(), List.of(HOTEL)));

        // Then
        assertThat(decision.goalId()).isEqualTo("goal-1");
        assertThat(told.toString()).contains(DefaultGoalInputClassifier.SYSTEM).contains("本智能体办理差旅事务");
    }

    @Test
    void classify_modelDoesNotAnswer_inputIsRejected() {
        // Given
        DefaultGoalInputClassifier classifier = new DefaultGoalInputClassifier((system, user) -> {
            throw new IllegalStateException("no answer");
        }, "");

        // When + Then
        assertThatThrownBy(() -> classifier.classify(new InputContext(
                request("确认"), List.of(), List.of())))
                .isInstanceOf(InputDecisionException.class);
    }

    @Test
    void classify_agentWroteIntoTheSharedContext_itIsToldToTheModel() {
        // Given
        StringBuilder told = new StringBuilder();
        DefaultGoalInputClassifier classifier = new DefaultGoalInputClassifier((system, user) -> {
            told.append(user);
            return "{\"action\":\"NEW\",\"description\":\"查询上海的酒店\"}";
        }, "");
        Map<String, Object> shared = Map.of("edp.suggestion", "{\"offers\":[{\"capabilityId\":\"cap.hotel.search\"}]}");

        // When
        classifier.classify(new InputContext(request("好的"), List.of(), List.of(), shared));

        // Then
        // The shared information comes before the input: the input stays the last line.
        assertThat(told.toString()).contains("Agent 记录在本会话中的共享信息").contains("edp.suggestion")
                .contains("cap.hotel.search").endsWith("最新输入：好的");
    }

    @Test
    void sharedText_entriesAnAgentCleared_areNotTold() {
        assertThat(DefaultGoalInputClassifier.sharedText(Map.of("cleared", "", "kept", "suggestion"))).isNotBlank()
                .contains("kept = \"suggestion\"").doesNotContain("cleared");
        assertThat(DefaultGoalInputClassifier.sharedText(Map.of("cleared", ""))).isEmpty();
    }
}
