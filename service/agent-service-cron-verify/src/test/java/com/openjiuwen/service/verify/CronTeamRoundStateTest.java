/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

/**
 * Regression coverage for the ported Python team round completion state machine.
 *
 * @since 0.1.6
 */
class CronTeamRoundStateTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void apply_leaderFinalWhileTaskOpen_waitsForTaskCompletion() throws Exception {
        CronTeamRoundState state = new CronTeamRoundState();
        state.apply(json("""
                {"event_type":"team.task","event":{"type":"team.task.created","task_id":"t1"}}
                """));
        assertThat(state.hasInFlightWork()).isTrue();

        state.apply(json("""
                {"event_type":"chat.final","role":"leader","content":"early summary"}
                """));
        assertThat(state.shouldEnd()).isFalse();

        state.apply(json("""
                {"event_type":"team.task","event":{"type":"team.task.completed","task_id":"t1"}}
                """));
        assertThat(state.hasInFlightWork()).isFalse();
        state.apply(json("""
                {"event_type":"chat.final","role":"leader","content":"final report"}
                """));
        assertThat(state.shouldEnd()).isTrue();
        assertThat(state.pickResultText()).isEqualTo("final report");
    }

    @Test
    void apply_teammateFinalAndPlaceholder_doNotCompleteRound() throws Exception {
        CronTeamRoundState state = new CronTeamRoundState();
        state.apply(json("""
                {"event_type":"chat.final","role":"teammate","member_name":"worker","content":"teammate"}
                """));
        state.apply(json("""
                {"event_type":"chat.final","role":"leader","content":"最终报告即将生成"}
                """));
        assertThat(state.shouldEnd()).isFalse();
        assertThat(state.getLeaderText()).isEmpty();
    }

    @Test
    void apply_teamCompleted_clearsInFlightAndUsesWorkflowFallback() throws Exception {
        CronTeamRoundState state = new CronTeamRoundState();
        state.apply(json("""
                {"event_type":"workflow.updated","workflow":{"id":"w1","status":"running","summary":"partial"}}
                """));
        assertThat(state.hasInFlightWork()).isTrue();
        state.apply(json("""
                {"event_type":"team.completed"}
                """));
        assertThat(state.hasInFlightWork()).isFalse();
        assertThat(state.shouldEnd()).isTrue();
        assertThat(state.pickResultText()).isEqualTo("partial");
    }

    @Test
    void resolveTimeoutResult_returnsPartialResultWithNotice() throws Exception {
        CronTeamRoundState state = new CronTeamRoundState();
        state.apply(json("""
                {"event_type":"chat.final","role":"leader","content":"partial report"}
                """));
        CronTeamRoundState.TeamTimeoutResult result = state.resolveTimeoutResult(2);
        assertThat(result.isSucceeded()).isFalse();
        assertThat(result.text()).contains("partial report").contains("任务流超时（>2min）");
    }

    private static JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }
}
