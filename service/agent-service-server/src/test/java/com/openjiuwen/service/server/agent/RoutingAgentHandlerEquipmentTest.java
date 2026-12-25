/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * Covers the equipment that is bound next to the model: single use, and the callback that reports a built agent.
 *
 * @since 2026-12-23
 */
class RoutingAgentHandlerEquipmentTest {
    private static final String CONVERSATION = "session-1";
    private static final TurnEquipment EQUIPMENT = new TurnEquipment(List.of(), Set.of("pdf"), "tenant", List.of());

    private final List<Object> events = new ArrayList<>();
    private final RoutingAgentHandler routing = new RoutingAgentHandler((profile, equipment, request) -> {
        events.add(equipment);
        return new StopRecorder();
    });

    @Test
    void prepareTask_boundEquipment_isUsedOnceAndReportedAfterTheBuild() {
        routing.bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);
        Optional<Object> token = routing.prepareTask(request());

        assertThat(events).containsExactly(EQUIPMENT, "prepared");
        routing.completeTask(token);
        assertThatThrownBy(() -> routing.prepareTask(request())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void prepareTask_modelOnlyBinding_hasNoEquipment() {
        routing.bind(profile(), CONVERSATION);
        routing.prepareTask(request());

        assertThat(events).containsExactly(TurnEquipment.NONE);
    }

    @Test
    void prepareTask_buildFails_doesNotReport() {
        RoutingAgentHandler failing = new RoutingAgentHandler((profile, equipment, request) -> {
            throw new IllegalStateException("not built");
        });
        failing.bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);

        assertThatThrownBy(() -> failing.prepareTask(request())).hasMessage("not built");
        assertThat(events).isEmpty();
    }

    @Test
    void prepareTask_reportFails_releasesTheAgentAndFreesTheConversation() {
        routing.bind(profile(), EQUIPMENT, () -> {
            throw new IllegalStateException("not saved");
        }, () -> false, CONVERSATION);

        assertThatThrownBy(() -> routing.prepareTask(request())).hasMessage("not saved");
        assertThat(events).containsExactly(EQUIPMENT, "stopped");

        routing.bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);
        assertThat(routing.prepareTask(request())).contains(CONVERSATION);
    }

    @Test
    void interrupt_duringTheBuild_reachesItAndEndsAsCancelled() {
        // The build reacts the way an MCP connect does, and reports the interrupt as a failure of its own.
        RoutingAgentHandler[] self = new RoutingAgentHandler[1];
        self[0] = new RoutingAgentHandler((profile, equipment, request) -> {
            assertThat(self[0].interrupt(CONVERSATION)).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            throw new McpUnavailableException(List.of("amap"));
        });
        self[0].bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);

        assertThatThrownBy(() -> self[0].prepareTask(request())).isInstanceOf(CancellationException.class)
                .hasCauseInstanceOf(McpUnavailableException.class);

        assertThat(Thread.interrupted()).as("interrupt flag left behind").isFalse();
        assertThat(self[0].interrupt(CONVERSATION)).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    void interrupt_duringABuildThatStillSucceeds_releasesTheAgent() {
        RoutingAgentHandler[] self = new RoutingAgentHandler[1];
        self[0] = new RoutingAgentHandler((profile, equipment, request) -> {
            self[0].interrupt(CONVERSATION);
            return new StopRecorder();
        });
        self[0].bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);

        assertThatThrownBy(() -> self[0].prepareTask(request())).isInstanceOf(CancellationException.class);

        assertThat(Thread.interrupted()).as("interrupt flag left behind").isFalse();
        assertThat(events).containsExactly("stopped");
    }

    @Test
    void prepareTask_cancelledBeforeTheBuild_doesNotBuild() {
        // The interrupt came before this handler knew the thread, so only the flag of the request tells.
        routing.bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> true, CONVERSATION);

        assertThatThrownBy(() -> routing.prepareTask(request())).isInstanceOf(CancellationException.class);

        assertThat(events).isEmpty();
        routing.bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);
        assertThat(routing.prepareTask(request())).contains(CONVERSATION);
    }

    @Test
    void streamQuery_cancelledBeforeItStarts_doesNotRunTheAgent() {
        routing.bind(profile(), EQUIPMENT, () -> events.add("prepared"), () -> false, CONVERSATION);
        Optional<Object> token = routing.prepareTask(request());
        events.clear();

        routing.streamQuery(request(), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                events.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
                events.add(error);
            }

            @Override
            public void onComplete() {
                events.add("completed");
            }

            @Override
            public boolean isCancelled() {
                return true;
            }
        });

        assertThat(events).isEmpty();
        routing.completeTask(token);
        assertThat(events).containsExactly("stopped");
    }

    private static ModelProfile profile() {
        return new ModelProfile("model", "https://example.invalid", "key", "OpenAI", 0.0, 0.0, null, true, "model",
                null, true, 0);
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId(CONVERSATION);
        return request;
    }

    private final class StopRecorder implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }

        @Override
        public void stop() {
            events.add("stopped");
        }
    }
}
