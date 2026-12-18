/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

/**
 * Handles the eight RPCs of phase one.
 *
 * <p>Every method receives the protocol-neutral {@link E2ARequestContext}, so an implementation works for the
 * WebSocket transport and the HTTP transport alike (design D6). The dispatcher owns routing, in-flight bookkeeping
 * and the {@code METHOD_NOT_FOUND} fallback; it never calls a method of this interface for an unknown RPC.
 *
 * <p>Unary methods return a {@link HandlerResult}. Streaming methods ({@link #chat} and {@link #history}) write
 * their frames to the supplied {@link ResponseChannel} and also send the terminal frame themselves, because the
 * number and order of frames depend on the execution.
 *
 * <p>Method names follow section 5.6 of the protocol design and are provisional (open point O2).
 *
 * @since 2026-12-18
 */
public interface E2ARequestHandler {

    /**
     * Handle {@code session.create}.
     *
     * @param request the request
     * @return new session metadata with a {@code created} field, or a failure
     */
    HandlerResult createSession(E2ARequestContext request);

    /**
     * Handle {@code session.list}.
     *
     * @param request the request
     * @return {@code sessions}, {@code total}, {@code limit} and {@code offset}
     */
    HandlerResult listSessions(E2ARequestContext request);

    /**
     * Handle {@code session.get_metadata}.
     *
     * @param request the request
     * @return session metadata, or {@code SESSION_NOT_FOUND}
     */
    HandlerResult getSession(E2ARequestContext request);

    /**
     * Handle {@code session.rename}.
     *
     * @param request the request
     * @return {@code session_id} and the new {@code title}
     */
    HandlerResult renameSession(E2ARequestContext request);

    /**
     * Handle {@code session.delete}.
     *
     * @param request the request
     * @return {@code session_id}
     */
    HandlerResult deleteSession(E2ARequestContext request);

    /**
     * Handle {@code history.get}: one {@code history.message} frame per record and a closing frame with
     * {@code status=done}.
     *
     * @param request the request
     * @param channel the channel to write frames to
     */
    void history(E2ARequestContext request, ResponseChannel channel);

    /**
     * Handle {@code chat.send}. Writes the visible events of the execution and the terminal frame.
     *
     * <p>When the request carries approval {@code answers} and a matching approval is pending, the handler
     * resumes the paused execution. Otherwise it starts a new execution.
     *
     * @param request the request
     * @param channel the channel to write frames to
     */
    void chat(E2ARequestContext request, ResponseChannel channel);

    /**
     * Handle {@code chat.interrupt}.
     *
     * @param request the request
     * @return {@code accepted}, {@code session_id} and {@code cancelled}
     */
    HandlerResult interrupt(E2ARequestContext request);
}
