/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Handler for tests of the skill and MCP families: records every request of the two families together with the entry
 * point it arrived at, and answers what the test asks for. The RPCs of phase one answer an empty result.
 *
 * @since 2026-12-23
 */
public class FamilyHandler implements E2ARequestHandler {

    /** One call as the handler saw it. */
    public record Call(String entryPoint, E2ARequestContext request, String thread) {
    }

    /** Calls of the two families in the order they arrived. */
    public final List<Call> calls = new CopyOnWriteArrayList<>();

    private final Function<E2ARequestContext, HandlerResult> answer;

    /**
     * Create a handler that answers every call with an empty result.
     */
    public FamilyHandler() {
        this(request -> HandlerResult.ok(Map.of()));
    }

    /**
     * Create a handler that computes every answer with the given function.
     *
     * @param answer computes the answer of a call of the two families
     */
    public FamilyHandler(Function<E2ARequestContext, HandlerResult> answer) {
        this.answer = answer;
    }

    /**
     * Returns the most recent call of the two families.
     *
     * @return the most recent call of the two families
     */
    public Call last() {
        return calls.get(calls.size() - 1);
    }

    @Override
    public HandlerResult skills(E2ARequestContext request) {
        calls.add(new Call("skills", request, Thread.currentThread().getName()));
        return answer.apply(request);
    }

    @Override
    public HandlerResult mcp(E2ARequestContext request) {
        calls.add(new Call("mcp", request, Thread.currentThread().getName()));
        return answer.apply(request);
    }

    @Override
    public HandlerResult createSession(E2ARequestContext request) {
        return HandlerResult.ok(Map.of());
    }

    @Override
    public HandlerResult listSessions(E2ARequestContext request) {
        return HandlerResult.ok(Map.of());
    }

    @Override
    public HandlerResult getSession(E2ARequestContext request) {
        return HandlerResult.ok(Map.of());
    }

    @Override
    public HandlerResult renameSession(E2ARequestContext request) {
        return HandlerResult.ok(Map.of());
    }

    @Override
    public HandlerResult deleteSession(E2ARequestContext request) {
        return HandlerResult.ok(Map.of());
    }

    @Override
    public void history(E2ARequestContext request, ResponseChannel channel) {
        channel.close();
    }

    @Override
    public void chat(E2ARequestContext request, ResponseChannel channel) {
        channel.close();
    }

    @Override
    public HandlerResult interrupt(E2ARequestContext request) {
        return HandlerResult.ok(Map.of());
    }
}
