/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.ScheduledExecutorService;

/**
 * Channel of a streamed HTTP request: writes every frame as an SSE record, sends a keepalive comment while no
 * frame is written, and completes the emitter when the answer ends.
 *
 * <p>{@link SseEmitter#send} is not safe to call from several threads at once, and a keepalive comment may
 * fall due while the sender pool writes a frame. Both writes therefore go through this channel's lock.
 */
final class SseChannel implements ResponseChannel {

    private static final Logger log = LoggerFactory.getLogger(SseChannel.class);

    private final SseEmitter emitter;
    private final SseKeepalive keepalive;
    private boolean isEnded;

    SseChannel(SseEmitter emitter, ScheduledExecutorService keepaliveScheduler) {
        this.emitter = emitter;
        this.keepalive = new SseKeepalive(keepaliveScheduler, this::writeKeepalive);
    }

    /**
     * Start the idle timer once the emitter has been handed to the container.
     */
    void start() {
        keepalive.start();
    }

    @Override
    public synchronized void send(E2AResponse frame) {
        if (isEnded) {
            return;
        }
        write(HttpFrames.sseData(frame));
        keepalive.touch();
    }

    @Override
    public synchronized void close() {
        if (isEnded) {
            return;
        }
        isEnded = true;
        keepalive.stop();
        emitter.complete();
    }

    private synchronized void writeKeepalive() {
        if (isEnded) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().comment(HttpFrames.KEEPALIVE_COMMENT));
        } catch (Exception closed) {
            abort(closed);
        }
    }

    private void write(String text) {
        try {
            emitter.send(text, MediaType.APPLICATION_JSON);
        } catch (Exception closed) {
            abort(closed);
        }
    }

    /**
     * The gateway went away. The stream is over; the dispatcher releases the request when it closes.
     *
     * @param cause the exception that reports that the gateway went away
     */
    private void abort(Exception cause) {
        log.debug("SSE stream closed by the peer: {}", cause.getMessage());
        isEnded = true;
        keepalive.stop();
        emitter.completeWithError(cause);
    }
}
