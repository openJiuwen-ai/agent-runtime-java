/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import java.util.Set;

/**
 * E2A wire constants shared by the envelope and response codecs.
 *
 * <p>Only the values used by phase one are listed. Method names, error codes and event types that
 * belong to other subsystems stay out of this class.
 *
 * @since 2026-12-18
 */
public final class E2AConstants {

    /** Value of {@code protocol_version} on every envelope and response. */
    public static final String PROTOCOL_VERSION = "1.0";

    /** {@code provenance.source_protocol} for frames produced by the protocol layer. */
    public static final String SOURCE_PROTOCOL_E2A = "e2a";

    /** {@code provenance.source_protocol} of a request the gateway converted from ACP. */
    public static final String SOURCE_PROTOCOL_ACP = "acp";

    /** {@code provenance.source_protocol} of a request the gateway converted from A2A. */
    public static final String SOURCE_PROTOCOL_A2A = "a2a";

    /** Response status of a terminal successful frame. */
    public static final String STATUS_SUCCEEDED = "succeeded";

    /** Response status of a terminal failed frame. */
    public static final String STATUS_FAILED = "failed";

    /** Response status of an intermediate streaming frame. */
    public static final String STATUS_IN_PROGRESS = "in_progress";

    /** Response kind of a terminal frame carrying {@code body.result}. */
    public static final String KIND_COMPLETE = "e2a.complete";

    /** Response kind of an intermediate streaming frame carrying {@code body.delta}. */
    public static final String KIND_CHUNK = "e2a.chunk";

    /** Response kind of a terminal frame carrying an error. */
    public static final String KIND_ERROR = "e2a.error";

    /** Fixed {@code body.code} of an error response; the business code goes to {@code body.details.code}. */
    public static final String BODY_CODE_AGENT_ERROR = "E2A.AGENT_ERROR";

    /** {@code body.code} of the frame returned when an inbound frame cannot be parsed. */
    public static final String CODE_INVALID_JSON = "E2A.INVALID_JSON";

    /** {@code response_id} of the frame returned when an inbound frame cannot be parsed. */
    public static final String RESPONSE_ID_INVALID_JSON = "invalid-json";

    /** Business code returned for a method outside the phase one RPC set. */
    public static final String CODE_METHOD_NOT_FOUND = "METHOD_NOT_FOUND";

    /** Business code returned when a handler rejects the request parameters. */
    public static final String CODE_BAD_REQUEST = "BAD_REQUEST";

    /** Session named in the request does not exist. */
    public static final String CODE_SESSION_NOT_FOUND = "SESSION_NOT_FOUND";

    /** Session already has a chat request in flight. */
    public static final String CODE_SESSION_BUSY = "SESSION_BUSY";

    /** Session waits for an approval answer and the request carries none. */
    public static final String CODE_APPROVAL_PENDING = "APPROVAL_PENDING";

    /** Business code returned when a handler asks for an unsupported mode. */
    public static final String CODE_MODE_NOT_IMPLEMENTED = "MODE_NOT_IMPLEMENTED";

    /** Business code returned when the handler fails for a reason outside the business codes. */
    public static final String CODE_AGENT_EXECUTION_ERROR = "AGENT_EXECUTION_ERROR";

    /**
     * Business code returned when the ingress pool is saturated. Not part of the design's error code table
     * (open point, recorded as RK-1); the gateway treats it like any other business failure.
     */
    public static final String CODE_SERVER_BUSY = "SERVER_BUSY";

    /** Business code carried by the {@code chat.error} event. */
    public static final String CODE_AGENT_STREAM_ERROR = "AGENT_STREAM_ERROR";

    /**
     * The RPCs implemented in phase one. The design counts the {@code METHOD_NOT_FOUND} fallback as the
     * ninth contract row, so the routed set holds eight method names.
     */
    public static final Set<String> PHASE_ONE_METHODS = Set.of(
            "session.create",
            "session.list",
            "session.get_metadata",
            "session.rename",
            "session.delete",
            "history.get",
            "chat.send",
            "chat.interrupt");

    private E2AConstants() {
    }
}
