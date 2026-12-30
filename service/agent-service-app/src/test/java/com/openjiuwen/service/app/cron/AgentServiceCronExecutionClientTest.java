/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.cron;

import com.openjiuwen.runtime.cron.CronExecutionRequest;
import com.openjiuwen.runtime.cron.CronExecutionResult;
import com.openjiuwen.runtime.cron.CronExecutionSession;
import com.openjiuwen.runtime.cron.CronTenantIdentity;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link AgentServiceCronExecutionClient}.
 *
 * @since 0.1.5
 */
class AgentServiceCronExecutionClientTest {

    @Test
    void openSessionAndRun_mapCronRequestToServeRequest() {
        List<ServeRequest> captured = new ArrayList<>();
        ServeOrchestrator orchestrator = new ServeOrchestrator() {
            @Override
            public QueryResponse query(ServeRequest request) {
                captured.add(request);
                return new QueryResponse(Map.of("content", "scheduled answer"), request.getConversationId());
            }

            @Override
            public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
                throw new UnsupportedOperationException("stream not used by cron");
            }

            @Override
            public void cancelActive(String conversationId) {
                throw new UnsupportedOperationException("cancel not used by cron");
            }

            @Override
            public void resetConversation(String conversationId) {
                throw new UnsupportedOperationException("reset not used by cron");
            }
        };
        AgentServiceCronExecutionClient client = new AgentServiceCronExecutionClient(orchestrator);
        CronExecutionRequest request = new CronExecutionRequest(
                "job-1:1767225600", "job-1", new CronTenantIdentity("group-a", "bot-a", "user-a"),
                "daily", "summarize yesterday", "agent", "project-7", "work", "model-x",
                Map.of(), List.of("mcp-a"), "web", 600, Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-01-01T00:00:00Z"), false);

        CronExecutionSession session = client.openSession(request);
        assertThat(session.sessionId()).isEqualTo("cron-job-1-1767225600");
        assertThat(session.awaitingApproval()).isFalse();

        CronExecutionResult result = client.run(session, request);
        assertThat(result.failed()).isFalse();
        assertThat(result.finalText()).isEqualTo("scheduled answer");
        assertThat(captured).hasSize(1);
        ServeRequest serveRequest = captured.get(0);
        assertThat(serveRequest.getConversationId()).isEqualTo("cron-job-1-1767225600");
        assertThat(serveRequest.getUserId()).isEqualTo("user-a");
        assertThat(serveRequest.getTenantId()).isEqualTo("group-a:bot-a");
        assertThat(serveRequest.getSpaceId()).isEqualTo("project-7");
        assertThat(serveRequest.getModelName()).isEqualTo("model-x");
        assertThat(serveRequest.isStream()).isFalse();
        assertThat(serveRequest.lastUserQuery()).isEqualTo("summarize yesterday");
        assertThat(serveRequest.getMetadata())
                .containsEntry("cron_id", "job-1")
                .containsEntry("run_id", "job-1:1767225600")
                .containsEntry("mode", "agent");
    }
}
