/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import reactor.core.publisher.Flux;

/**
 * Converts one external protocol to and from the runtime's protocol-neutral model.
 *
 * <p>An adapter is registered per agent and entry point. The same adapter decodes the requests of
 * an entry point and encodes its responses, so that a request is never decoded by one protocol and
 * answered in another.
 *
 * <p>Implementations must not contain protocol types of another protocol. In particular, a
 * non-A2A adapter must not depend on the A2A SDK.
 *
 * @since 0.1.6
 */
public interface ProtocolAdapter {

    /**
     * Returns the name of the protocol, for example {@code a2a} or {@code custom-rest}.
     *
     * @return protocol name
     */
    String protocol();

    /**
     * Decodes a request into an input message.
     *
     * @param request the request as read by the network layer
     * @return the input message
     * @throws ProtocolDecodeException when the request cannot be decoded
     */
    InboundMessage decode(InboundRequest request);

    /**
     * Encodes a stream of output events as frames of the protocol.
     *
     * @param events output events of one task
     * @return encoded frames, in the order of the events
     */
    Flux<OutboundFrame> encodeStream(Flux<OutputEvent> events);

    /**
     * Encodes the final outcome of a run as a synchronous response.
     *
     * @param result final outcome
     * @return encoded response
     */
    OutboundResponse encodeResult(RunResult result);

    /**
     * Encodes an error as a response.
     *
     * @param error the error
     * @return encoded response
     */
    OutboundResponse encodeError(RuntimeError error);
}
