/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.event.HarnessChunkEventMapper;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.SessionCreateRequest;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/**
 * Covers how a turn ends when its agent never ran or was cancelled, and that every end leaves the session usable.
 *
 * @since 2026-12-23
 */
class ChatExecutionTest {

    @TempDir
    Path home;

    private final CancellableChannel channel = new CancellableChannel();
    private FileSessionStore store;
    private String session;

    @BeforeEach
    void createSession() {
        store = new FileSessionStore(home.resolve("sessions"));
        session = store.create(new SessionCreateRequest("token", "web", "", "", "agent", "work", "", "", ""))
                .metadata().sessionId();
        store.markProcessing(session, true);
    }

    @Test
    void run_cancelledWhileTheAgentIsBuilt_endsAsCancelled() {
        // The production orchestrator checks for cancellation after it built the agent and then just returns.
        run(observer -> channel.isCancelled = true);

        assertEndedAs("cancelled");
    }

    @Test
    void run_returnsWithoutAnEnd_endsAsCancelled() {
        // A drain at shutdown cancels the stream inside the orchestrator; the channel does not know about it.
        run(observer -> { });

        assertEndedAs("cancelled");
    }

    @Test
    void run_connectFailsAfterTheUserCancelled_endsAsCancelled() {
        run(observer -> {
            channel.isCancelled = true;
            throw new McpUnavailableException(List.of("amap"));
        });

        assertEndedAs("cancelled");
        assertThat(channel.frames.toString()).doesNotContain("chat.error");
    }

    @Test
    void run_agentReportsAnErrorAfterTheUserCancelled_endsAsCancelled() {
        run(observer -> {
            channel.isCancelled = true;
            observer.onError(new IllegalStateException("interrupted"));
        });

        assertEndedAs("cancelled");
    }

    @Test
    void run_buildCancelledByTheServer_endsAsCancelled() {
        run(observer -> {
            throw new CancellationException("shutdown");
        });

        assertEndedAs("cancelled");
    }

    @Test
    void run_connectFails_endsAsError() {
        run(observer -> {
            throw new McpUnavailableException(List.of("amap"));
        });

        assertEndedAs("error");
        assertThat(channel.frames.toString()).contains("Requested MCP capability unavailable: amap");
    }

    @Test
    void run_interruptedThread_stillRecordsTheEndAndIsReturnedClean() {
        // The store locks a file, which fails on an interrupted thread.
        run(observer -> {
            channel.isCancelled = true;
            Thread.currentThread().interrupt();
            observer.onComplete();
            Thread.currentThread().interrupt();
        });

        assertThat(Thread.interrupted()).as("interrupt flag left behind").isFalse();
        assertEndedAs("cancelled");
    }

    private void run(Consumer<QueryStreamObserver> turn) {
        ChatExecution execution = new ChatExecution(session, "req-1", "web", store, new ScriptedOrchestrator(turn),
                new HarnessChunkEventMapper(), channel, false, false, paused -> { });
        execution.run(new ServeRequest());
        assertThat(execution.isTerminal()).isTrue();
    }

    private void assertEndedAs(String status) {
        assertThat(channel.isClosed).isTrue();
        assertThat(store.recentHistory(session, 10)).extracting(HistoryRecord::terminalStatus)
                .containsExactly(status);
        assertThat(store.get(session).orElseThrow().isProcessing()).isFalse();
    }

    private record ScriptedOrchestrator(Consumer<QueryStreamObserver> turn) implements ServeOrchestrator {
        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            turn.accept(observer);
        }

        @Override
        public void cancelActive(String conversationId) {
            // Not used by an execution.
        }

        @Override
        public void resetConversation(String conversationId) {
            // Not used by an execution.
        }
    }

    private static final class CancellableChannel implements ResponseChannel {
        private final List<Object> frames = new ArrayList<>();
        private boolean isCancelled;
        private boolean isClosed;

        @Override
        public void send(E2AResponse response) {
            frames.add(response.body());
        }

        @Override
        public void close() {
            isClosed = true;
        }

        @Override
        public boolean isCancelled() {
            return isCancelled;
        }
    }
}
