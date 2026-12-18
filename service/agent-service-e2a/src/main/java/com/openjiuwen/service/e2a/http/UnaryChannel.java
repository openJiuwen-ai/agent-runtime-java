/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Channel of a unary HTTP request: keeps the frame that answers the request.
 *
 * <p>A handler may write intermediate frames first, for example when it always streams and the gateway asked
 * for a plain answer. The terminal frame wins; the last frame is used when none was marked terminal, so a
 * handler that forgets the terminal flag still produces an answer instead of an empty one.
 *
 * <p>With record collection on, every {@code history.message} frame is gathered into a list and merged into the
 * terminal frame's result, under {@link #RECORDS_KEY}. That serves a handler which streams the records of
 * {@code history.get} although the gateway called it without asking for a stream: without the merge, only the
 * closing frame would be answered and the records would be lost. Collection is off by default, because for
 * other requests the intermediate frames are partial output that must not end up in the answer.
 */
final class UnaryChannel implements ResponseChannel {

    /** Key of the collected records inside the answered result. */
    static final String RECORDS_KEY = "messages";

    private final boolean collectRecords;

    private E2AResponse terminal;
    private E2AResponse last;
    private List<Object> records = new ArrayList<>();

    UnaryChannel() {
        this(false);
    }

    UnaryChannel(boolean collectRecords) {
        this.collectRecords = collectRecords;
    }

    @Override
    public synchronized void send(E2AResponse frame) {
        last = frame;
        if (collectRecords && !frame.finalFrame() && isRecord(frame)) {
            records.add(frame.body().get(E2AResponse.BODY_DELTA));
            return;
        }
        if (frame.finalFrame()) {
            terminal = frame;
        }
    }

    @Override
    public void close() {
        // The controller reads the frame after dispatch returns.
    }

    /**
     * @return the frame that answers the request: the terminal frame, else the last frame, else null when
     *         nothing was written. When records were collected, the result of the frame carries them.
     */
    synchronized E2AResponse response() {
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
                frame.finalFrame(), frame.status(), frame.responseKind(), frame.timestamp(), body,
                frame.channel(), frame.stream());
    }

    /** True when a frame carries one {@code history.message} record as its delta. */
    private static boolean isRecord(E2AResponse frame) {
        Object delta = frame.body().get(E2AResponse.BODY_DELTA);
        return delta instanceof Map<?, ?> event
                && E2AResponse.EVENT_HISTORY_MESSAGE.equals(event.get(E2AResponse.BODY_EVENT_TYPE));
    }
}
