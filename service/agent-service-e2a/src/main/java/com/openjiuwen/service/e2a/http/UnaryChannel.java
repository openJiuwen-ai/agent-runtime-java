/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Channel of a unary HTTP request: keeps the frame that answers the request.
 *
 * <p>A handler may write intermediate frames first, for example when it always streams and the gateway asked
 * for a plain answer. The terminal frame wins; the last frame is used when none was marked terminal, so a
 * handler that forgets the terminal flag still produces an answer instead of an empty one.
 *
 * <p>The dispatcher forwards the frames of a chat answer through an ordered sender driven by another thread,
 * so a frame can arrive after {@code dispatch} has returned. {@link #close()} is queued behind every frame, so
 * it is the point at which the answer is complete; {@link #awaitClose()} lets the controller wait for it
 * instead of reading an answer that has not arrived yet.
 *
 * <p>With record collection on, every {@code history.message} frame is gathered into a list and merged into the
 * terminal frame's result, under {@link #RECORDS_KEY}. That serves a handler which streams the records of
 * {@code history.get} although the gateway called it without asking for a stream: without the merge, only the
 * closing frame would be answered and the records would be lost. Collection is off by default, because for
 * other requests the intermediate frames are partial output that must not end up in the answer.
 *
 * <p>A failed chat is an exception to "the terminal frame wins". The handler ends a chat the same way on every
 * ingress: a {@code chat.error} event, then the closing {@code chat.final}. Over WebSocket the gateway reads the
 * event and treats it as the failure. An aggregated answer has no events, so the {@code chat.error} frame is kept
 * here and the answer is turned into a failure that carries its code, instead of the empty success the closing
 * frame alone would produce.
 */
final class UnaryChannel implements ResponseChannel {

    /** Key of the collected records inside the answered result. */
    static final String RECORDS_KEY = "messages";

    private static final String EVENT_ERROR = "error";

    private final boolean shouldCollectRecords;
    private final CountDownLatch closedSignal = new CountDownLatch(1);

    private E2AResponse terminal;
    private E2AResponse last;
    private Map<String, Object> chatError;
    private List<Object> records = new ArrayList<>();

    UnaryChannel() {
        this(false);
    }

    UnaryChannel(boolean shouldCollectRecords) {
        this.shouldCollectRecords = shouldCollectRecords;
    }

    @Override
    public synchronized void send(E2AResponse frame) {
        last = frame;
        if (shouldCollectRecords && !frame.isFinalFrame() && isRecord(frame)) {
            records.add(frame.body().get(E2AResponse.BODY_DELTA));
            return;
        }
        if (chatError == null && isChatError(frame)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> event = (Map<String, Object>) frame.body().get(E2AResponse.BODY_DELTA);
            chatError = event;
        }
        if (frame.isFinalFrame()) {
            terminal = frame;
        }
    }

    /**
     * Signals that every frame of the answer has been delivered.
     */
    @Override
    public void close() {
        closedSignal.countDown();
    }

    /**
     * Waits for {@link #close()}, which the dispatcher queues behind the last frame of the answer.
     *
     * @param timeout how long to wait
     * @return whether the answer was closed in time
     * @throws InterruptedException when the waiting thread is interrupted
     */
    boolean awaitClose(Duration timeout) throws InterruptedException {
        return closedSignal.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Returns the frame that answers the request: the failure of a chat that ended with a {@code chat.error} event,
     *         else the terminal frame, else the last frame, else {@code null} when nothing was written. When records
     *         were collected, the result of the frame carries them.
     *
     * @return the frame that answers the request: the failure of a chat that ended with a {@code chat.error} event,
     *         else the terminal frame, else the last frame, else {@code null} when nothing was written. When records
     *         were collected, the result of the frame carries them
     */
    synchronized E2AResponse response() {
        if (chatError != null) {
            return failedChat();
        }
        E2AResponse frame = terminal != null ? terminal : last;
        if (frame == null || records.isEmpty()) {
            return frame;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        Object result = frame.body().get(E2AResponse.BODY_RESULT);
        if (result instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                merged.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        merged.put(RECORDS_KEY, List.copyOf(records));
        Map<String, Object> body = new LinkedHashMap<>(frame.body());
        body.put(E2AResponse.BODY_RESULT, merged);
        return new E2AResponse(frame.protocolVersion(), frame.responseId(), frame.requestId(), frame.sequence(),
                frame.isFinalFrame(), frame.status(), frame.responseKind(), frame.timestamp(), body,
                frame.channel(), frame.isStream());
    }

    /**
     * Returns whether a frame carries one {@code history.message} record as its delta.
     *
     * @param frame the frame that is checked
     * @return whether the frame carries one {@code history.message} record as its delta
     */
    private static boolean isRecord(E2AResponse frame) {
        Object delta = frame.body().get(E2AResponse.BODY_DELTA);
        return delta instanceof Map<?, ?> event
                && E2AResponse.EVENT_HISTORY_MESSAGE.equals(event.get(E2AResponse.BODY_EVENT_TYPE));
    }

    /**
     * Returns whether a frame carries a {@code chat.error} event as its delta.
     *
     * @param frame the frame that is checked
     * @return whether the frame carries a {@code chat.error} event as its delta
     */
    private static boolean isChatError(E2AResponse frame) {
        Object delta = frame.body().get(E2AResponse.BODY_DELTA);
        return delta instanceof Map<?, ?> event
                && E2AResponse.EVENT_CHAT_ERROR.equals(event.get(E2AResponse.BODY_EVENT_TYPE));
    }

    /**
     * Builds the error frame a failed chat is answered with: the event's code and text, the request's identity
     * and channel taken from the frame that closed the stream, which is the last one the handler wrote.
     *
     * @return the error frame
     */
    private E2AResponse failedChat() {
        E2AResponse closing = terminal != null ? terminal : last;
        String requestId = closing == null ? null : closing.requestId();
        String channel = closing == null ? null : closing.channel();
        Object code = chatError.get(E2AResponse.BODY_CODE);
        Object message = chatError.get(EVENT_ERROR);
        return E2AResponse.error(requestId, code == null ? E2AConstants.CODE_AGENT_STREAM_ERROR : String.valueOf(code),
                message == null ? "Agent stream failed" : String.valueOf(message), channel);
    }
}
