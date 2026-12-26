/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import com.openjiuwen.service.e2a.wire.E2AResponse;

/**
 * The channel a handler uses to answer a request.
 *
 * <p>Each transport supplies its own channel: the WebSocket channel serializes frames and writes them to the
 * socket, the HTTP channel converts frames into SSE events or collects them for a unary response. Handlers only
 * see this interface, which keeps them transport-neutral (design D6).
 *
 * <p>Frames sent through the channel are delivered in submission order. A handler that streams must call
 * {@link #close()} exactly once, after the last frame, so the dispatcher can release the session. A frame sent
 * after {@code close} is dropped.
 *
 * <p>A streaming handler should poll {@link #isCancelled()} between steps and stop when it returns true, because
 * the gateway has interrupted the request or closed its connection. A handler that never polls keeps running
 * until it finishes on its own; its frames are still delivered, since an interrupted request may legitimately
 * send its closing frame.
 *
 * @since 2026-12-18
 */
public interface ResponseChannel {

    /**
     * Deliver one frame to the gateway.
     *
     * @param response the frame
     */
    void send(E2AResponse response);

    /**
     * End the answer. No frame may be sent after this call.
     */
    void close();

    /**
     * Whether the request was cancelled: the gateway interrupted it or closed its connection, or the server is
     * shutting down. Cancellation does not close the channel; the handler decides how to end the answer.
     *
     * @return true once the request has been cancelled
     */
    default boolean isCancelled() {
        return false;
    }
}
