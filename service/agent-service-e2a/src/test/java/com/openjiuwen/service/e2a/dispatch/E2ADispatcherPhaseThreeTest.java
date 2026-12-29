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

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Tests the routing of the connector store, the skill markets and the generated skills, and which executor runs them.
 *
 * @since 2026-12-28
 */
class E2ADispatcherPhaseThreeTest {
    private final FamilyHandler handler = new FamilyHandler();
    private final Map<CallPools.Kind, Deque<Runnable>> queued = new EnumMap<>(CallPools.Kind.class);
    private final RecordingChannel channel = new RecordingChannel();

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

        private Object code() {
            assertThat(frames).hasSize(1);
            assertThat(frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            return ((Map<?, ?>) frames.get(0).body().get(E2AResponse.BODY_DETAILS)).get(E2AResponse.BODY_CODE);
        }
    }

    private static E2ARequestContext request(String method) {
        return new E2ARequestContext(method, Map.of(), null, "r1", "u1", "web", false, Map.of());
    }

    @Test
    void dispatch_methodsOfPhaseThree_reachTheEntryPointOfTheirFamily() {
        E2ADispatcher dispatcher = new E2ADispatcher(handler, null);

        for (String method : E2AConstants.PHASE_THREE_METHODS) {
            RecordingChannel answered = new RecordingChannel();
            dispatcher.dispatch(request(method), answered, "c1");

            assertThat(handler.last().request().method()).isEqualTo(method);
            assertThat(handler.last().entryPoint()).as(method).isEqualTo(method.startsWith("skills.")
                    ? "skills" : "mcp");
            assertThat(answered.frames).as(method).singleElement()
                    .extracting(E2AResponse::responseKind).isEqualTo(E2AConstants.KIND_COMPLETE);
            assertThat(answered.isClosed).as(method).isTrue();
        }
        assertThat(handler.calls).hasSize(28);
    }

    @Test
    void dispatch_methodsOfPhaseThree_runWhereTheirDurationBelongs() {
        E2ADispatcher dispatcher = E2ADispatcher.withPools(handler, null, this::queue);

        E2AConstants.PHASE_THREE_METHODS.forEach(method ->
                dispatcher.dispatch(request(method), new RecordingChannel(), "c1"));

        // Only what reads local state answers on the calling thread.
        assertThat(handler.calls).extracting(call -> call.request().method()).containsExactlyInAnyOrder(
                "mcp.sources.providers", "skills.source.providers", "skills.clawhub.get_token",
                "skills.clawhub.set_token", "skills.skillnet.install_status", "skills.rebuild_status");
        assertThat(queued.get(CallPools.Kind.SLOW)).hasSize(19);
        assertThat(methodsOf(CallPools.Kind.CONNECT)).containsExactly("mcp.install");
        assertThat(methodsOf(CallPools.Kind.PERSON)).containsExactly("mcp.wait_auth");
        assertThat(methodsOf(CallPools.Kind.AGENT)).containsExactly("skills.create_from_knowledge");
    }

    @ParameterizedTest
    @CsvSource({"mcp.connect, mcp.list", "mcp.connect, mcp.show", "mcp.connect, mcp.disconnect",
        "mcp.connect, mcp.uninstall", "mcp.install, mcp.delete_custom", "skills.create_from_knowledge, mcp.wait_auth",
        "mcp.wait_auth, skills.create_from_knowledge", "mcp.wait_auth, mcp.connect"})
    void dispatch_poolOfOneKindFull_refusesThatKindAndServesTheOther(String hanging, String other) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch served = new CountDownLatch(1);
        FamilyHandler blocking = new FamilyHandler(request -> {
            if (request.method().equals(hanging)) {
                await(release);
            } else {
                served.countDown();
            }
            return HandlerResult.ok(Map.of());
        });
        try (CallPools pools = new CallPools()) {
            E2ADispatcher dispatcher = E2ADispatcher.withPools(blocking, null, pools::pool);
            // More calls than threads and places in the queue: the last one finds the pool full.
            RecordingChannel last = channel;
            for (int i = 0; i < 64 && last.frames.isEmpty(); i++) {
                last = new RecordingChannel();
                dispatcher.dispatch(request(hanging), last, "c1");
            }
            dispatcher.dispatch(request(other), new RecordingChannel(), "c1");

            assertThat(last.code()).isEqualTo(E2AConstants.CODE_SERVER_BUSY);
            assertThat(served.await(10, TimeUnit.SECONDS)).as(other + " gets a thread").isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void shutdown_whileLongCallWaits_answersErrorWithoutRunningIt() {
        E2ADispatcher dispatcher = E2ADispatcher.withPools(handler, null, this::queue);
        dispatcher.dispatch(request("mcp.wait_auth"), channel, "c1");

        dispatcher.shutdown();
        queued.get(CallPools.Kind.PERSON).remove().run();

        assertThat(channel.code()).isEqualTo(E2AConstants.CODE_AGENT_EXECUTION_ERROR);
        assertThat(handler.calls).isEmpty();
    }

    @Test
    void dispatch_businessFailureOfPhaseThree_keepsItsCodeAndFields() {
        Map<String, Object> fields = Map.of("type", "connect_failed", "name", "demo", "runtime", "node");
        E2ADispatcher dispatcher = new E2ADispatcher(new FamilyHandler(request ->
                HandlerResult.fail("MCP_AUTH_FAILED", "login failed", fields)), null);

        dispatcher.dispatch(request("mcp.wait_auth"), channel, "c1");

        assertThat(channel.code()).isEqualTo("MCP_AUTH_FAILED");
        assertThat(channel.frames.get(0).body().get(E2AResponse.BODY_DETAILS))
                .asInstanceOf(InstanceOfAssertFactories.MAP).containsAllEntriesOf(fields);
    }

    @Test
    void methodSets_ofTheThreePhases_doNotOverlap() {
        assertThat(E2AConstants.PHASE_THREE_METHODS).doesNotContainAnyElementsOf(E2AConstants.PHASE_TWO_METHODS)
                .doesNotContainAnyElementsOf(E2AConstants.PHASE_ONE_METHODS);
        assertThat(Set.copyOf(E2AConstants.PHASE_THREE_METHODS)).hasSize(28);
    }

    private Executor queue(CallPools.Kind kind) {
        return queued.computeIfAbsent(kind, ignored -> new ArrayDeque<>())::add;
    }

    /**
     * Runs what waits for a pool and returns the methods the handler saw.
     *
     * @param kind the pool whose queued calls run
     * @return the methods of those calls, in the order they were queued
     */
    private List<String> methodsOf(CallPools.Kind kind) {
        handler.calls.clear();
        queued.get(kind).forEach(Runnable::run);
        return handler.calls.stream().map(call -> call.request().method()).toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException("The blocked call was interrupted", interrupted);
        }
    }
}
