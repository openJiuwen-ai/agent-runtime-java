/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.DefaultServeOrchestrator;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeInputBoundary;
import com.openjiuwen.service.spec.spi.ServeInputBoundaryFactory;
import com.openjiuwen.service.spec.spi.ServeRootState;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/** Regression tests for direct input settlement. */
class RootInputInvocationTest {
    private final List<ServeRootState> settlements = new ArrayList<>();
    private final AgentHandler handler = mock(AgentHandler.class);
    private final DefaultServeOrchestrator orchestrator = new DefaultServeOrchestrator(handler,
            new ActiveStreamRegistry());

    @Test
    void query_failedPreparation_doesNotOpenInput() {
        ServeRequest request = request();
        when(handler.prepareTask(request)).thenThrow(new IllegalStateException("not admitted"));

        assertThatThrownBy(() -> orchestrator.query(request)).isInstanceOf(IllegalStateException.class);
        assertThat(request.getInputTurnContext()).isInstanceOf(ServeInputBoundaryFactory.class);
        assertThat(settlements).isEmpty();
    }

    @Test
    void query_opaqueCancelEnvelope_settlesCancellation() {
        when(handler.query(any())).thenReturn(new QueryResponse(Map.of("_cancel", "cancelled"), "session"));

        orchestrator.query(request());

        assertThat(settlements).containsExactly(ServeRootState.CANCELLED);
    }

    @Test
    void streamQuery_disconnected_doesNotSettleCancellation() {
        var downstream = mock(QueryStreamObserver.class);
        when(downstream.isCancelled()).thenReturn(true);
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onComplete();
            return null;
        }).when(handler).streamQuery(any(), any());

        orchestrator.streamQuery(request(), downstream);

        assertThat(settlements).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamQuery_cancelException_distinguishesDisconnect(boolean isDisconnected) {
        var downstream = mock(QueryStreamObserver.class);
        when(downstream.isCancelled()).thenReturn(isDisconnected);
        doThrow(new CancellationException("stream cancelled")).when(handler).streamQuery(any(), any());

        orchestrator.streamQuery(request(), downstream);

        verify(downstream).onComplete();
        if (isDisconnected) {
            assertThat(settlements).isEmpty();
        } else {
            assertThat(settlements).containsExactly(ServeRootState.CANCELLED);
        }
    }

    @Test
    void streamQuery_lateCancel_keepsCompletedSettlement() {
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onComplete();
            throw new CancellationException("late cancellation");
        }).when(handler).streamQuery(any(), any());

        orchestrator.streamQuery(request(), mock(QueryStreamObserver.class));

        assertThat(settlements).containsExactly(ServeRootState.COMPLETED);
    }

    @Test
    void streamQuery_confirmedCancel_preservesResponse() {
        var downstream = mock(QueryStreamObserver.class);
        var response = new QueryResponse(null, "session", Map.of("usage", 12));
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CANCEL, "runtime cancellation"));
            observer.onComplete(response);
            return null;
        }).when(handler).streamQuery(any(), any());

        orchestrator.streamQuery(request(), downstream);

        verify(downstream).onComplete(response);
        assertThat(settlements).containsExactly(ServeRootState.CANCELLED);
    }

    @Test
    void streamQuery_cleanupFailureAfterAdmission_settlesFailure() {
        var downstream = mock(QueryStreamObserver.class);
        var taskToken = Optional.<Object>of(new Object());
        when(handler.prepareTask(any())).thenReturn(taskToken);
        var cleanupFailure = new IllegalStateException("cleanup failed");
        doThrow(cleanupFailure).when(handler).completeTask(taskToken);

        assertThatThrownBy(() -> orchestrator.streamQuery(request(), downstream)).isSameAs(cleanupFailure);
        assertThat(settlements).containsExactly(ServeRootState.FAILED);
    }

    private ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("session");
        request.setInputTurnContext((ServeInputBoundaryFactory) accepted -> new ServeInputBoundary() {
            @Override
            public Object context() {
                return new Object();
            }

            @Override
            public void finish(ServeRootState state) {
                settlements.add(state);
            }
        });
        return request;
    }
}
