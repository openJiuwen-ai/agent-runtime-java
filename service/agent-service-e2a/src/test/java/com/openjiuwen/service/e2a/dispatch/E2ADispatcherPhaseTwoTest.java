/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.FamilyHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;

/**
 * Tests the routing of the skill and MCP families and the executor of slow calls.
 *
 * @since 2026-12-23
 */
class E2ADispatcherPhaseTwoTest {
    /** Channel that records frames and whether it was closed. */
    private static final class RecordingChannel implements ResponseChannel {
        private final List<E2AResponse> frames = new CopyOnWriteArrayList<>();
        private volatile boolean isClosed;

        @Override
        public void send(E2AResponse response) {
            assertThat(isClosed).as("frame after close").isFalse();
            frames.add(response);
        }

        @Override
        public void close() {
            isClosed = true;
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> details() {
            assertThat(frames).hasSize(1);
            assertThat(frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            return (Map<String, Object>) frames.get(0).body().get("details");
        }
    }

    private static E2ARequestContext request(String method) {
        return new E2ARequestContext(method, Map.of(), null, "r1", "u1", "web", false, Map.of());
    }

    @Test
    void dispatch_methodsOfPhaseTwo_reachTheEntryPointOfTheirFamily() {
        FamilyHandler handler = new FamilyHandler();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, null);

        for (String method : E2AConstants.PHASE_TWO_METHODS) {
            RecordingChannel channel = new RecordingChannel();
            dispatcher.dispatch(request(method), channel, "c1");

            assertThat(handler.last().request().method()).isEqualTo(method);
            assertThat(handler.last().entryPoint()).as(method).isEqualTo(method.startsWith("mcp.") ? "mcp" : "skills");
            assertThat(channel.frames).as(method).hasSize(1);
            assertThat(channel.frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_COMPLETE);
            assertThat(channel.isClosed).as(method).isTrue();
        }
        assertThat(handler.calls).hasSize(20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"skills.installed", "skills.install", "skills.marketplace.list", "skills.",
        "skills.LIST", "mcp.oauth_start", "mcp.sources_providers", "mcp.server.list", "skills.skillnet.evaluate",
        "skills.teamskillshub.publish", "plugin_packages.update"})
    void dispatch_otherMethodOfAFamily_answersMethodNotFound(String method) {
        FamilyHandler handler = new FamilyHandler();
        RecordingChannel channel = new RecordingChannel();

        new E2ADispatcher(handler, null).dispatch(request(method), channel, "c1");

        assertThat(channel.details()).containsEntry("code", E2AConstants.CODE_METHOD_NOT_FOUND);
        assertThat(handler.calls).isEmpty();
    }

    @Test
    void dispatch_failureWithDetails_placesThemNextToTheCode() {
        FamilyHandler handler = new FamilyHandler(request -> HandlerResult.fail("SKILL_ALREADY_EXISTS", "exists",
                Map.of("detail_key", "skills.exists", "detail_params", Map.of("name", "demo"), "code", "forged")));
        RecordingChannel channel = new RecordingChannel();

        new E2ADispatcher(handler, null).dispatch(request("skills.import_upload"), channel, "c1");

        assertThat(channel.details()).containsEntry("code", "SKILL_ALREADY_EXISTS").containsEntry("error", "exists")
                .containsEntry("detail_key", "skills.exists").containsEntry("detail_params", Map.of("name", "demo"));
        assertThat(channel.isClosed).isTrue();
    }

    @Test
    void dispatch_onlySlowMethods_useTheSlowExecutor() {
        Deque<Runnable> queued = new ArrayDeque<>();
        FamilyHandler handler = new FamilyHandler();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, null, queued::add);

        for (String method : E2AConstants.PHASE_TWO_METHODS) {
            dispatcher.dispatch(request(method), new RecordingChannel(), "c1");
        }

        // Every other method, mcp.cancel_connect among them, was answered while the slow ones still wait. The
        // listing of the connector store is slow since it asks a hub.
        assertThat(handler.calls).hasSize(12).noneMatch(call -> Set.of("mcp.connect", "mcp.list", "mcp.show",
                "mcp.disconnect", "mcp.uninstall", "mcp.delete_custom",
                "skills.import_upload", "skills.import_local").contains(call.request().method()));
        assertThat(queued).hasSize(8);
        queued.forEach(Runnable::run);
        assertThat(handler.calls).hasSize(20);
    }

    @Test
    void dispatch_slowCall_answersOnlyWhenTheExecutorRanIt() {
        Deque<Runnable> queued = new ArrayDeque<>();
        E2ADispatcher dispatcher = new E2ADispatcher(new FamilyHandler(), null, queued::add);
        RecordingChannel channel = new RecordingChannel();

        dispatcher.dispatch(request("mcp.connect"), channel, "c1");
        assertThat(channel.frames).isEmpty();
        assertThat(channel.isClosed).isFalse();

        queued.remove().run();
        assertThat(channel.frames).hasSize(1);
        assertThat(channel.isClosed).isTrue();
    }

    @Test
    void dispatch_slowExecutorFull_answersServerBusy() {
        FamilyHandler handler = new FamilyHandler();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, null, task -> {
            throw new RejectedExecutionException("full");
        });
        RecordingChannel channel = new RecordingChannel();

        dispatcher.dispatch(request("mcp.connect"), channel, "c1");

        assertThat(channel.details()).containsEntry("code", E2AConstants.CODE_SERVER_BUSY);
        assertThat(channel.isClosed).isTrue();
        assertThat(handler.calls).isEmpty();
    }

    @Test
    void dispatch_slowCallThrows_answersExecutionError() {
        Deque<Runnable> queued = new ArrayDeque<>();
        E2ADispatcher dispatcher = new E2ADispatcher(new FamilyHandler(request -> {
            throw new IllegalStateException("broken");
        }), null, queued::add);
        RecordingChannel channel = new RecordingChannel();

        dispatcher.dispatch(request("skills.import_local"), channel, "c1");
        queued.remove().run();

        assertThat(channel.details()).containsEntry("code", E2AConstants.CODE_AGENT_EXECUTION_ERROR)
                .containsEntry("error", "broken");
        assertThat(channel.isClosed).isTrue();
    }

    @Test
    void dispatch_handlerRejectsInternally_isNotReportedAsServerBusy() {
        E2ADispatcher dispatcher = new E2ADispatcher(new FamilyHandler(request -> {
            throw new RejectedExecutionException("a pool of the handler");
        }), null, Runnable::run);
        RecordingChannel channel = new RecordingChannel();

        dispatcher.dispatch(request("mcp.connect"), channel, "c1");

        assertThat(channel.details()).containsEntry("code", E2AConstants.CODE_AGENT_EXECUTION_ERROR);
    }

    @Test
    void shutdown_whileSlowCallWaits_answersErrorWithoutRunningIt() {
        Deque<Runnable> queued = new ArrayDeque<>();
        FamilyHandler handler = new FamilyHandler();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, null, queued::add);
        RecordingChannel channel = new RecordingChannel();
        dispatcher.dispatch(request("mcp.connect"), channel, "c1");

        dispatcher.shutdown();
        queued.remove().run();

        assertThat(channel.details()).containsEntry("code", E2AConstants.CODE_AGENT_EXECUTION_ERROR);
        assertThat(handler.calls).isEmpty();
    }
}
