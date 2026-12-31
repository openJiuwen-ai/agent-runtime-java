/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AEnvelope;
import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.e2a.wire.WireCodec;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.SessionLimitExceededException;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * WebSocket ingress of the personal edition.
 *
 * <p>Connection lifecycle:
 * <ol>
 *   <li>On connect, send the {@code connection.ack} event so the gateway's handshake completes</li>
 *   <li>On each text frame, decode an {@link E2AEnvelope}, build the request context and hand it to the
 *       dispatcher. The dispatch body runs on a pool so the I/O thread keeps reading ping and pong frames</li>
 *   <li>On close, cancel everything the connection held</li>
 * </ol>
 *
 * @since 2026-12-18
 */
public class E2AWireHandler extends TextWebSocketHandler {
    /** Send time limit of the per-connection decorator, in milliseconds. */
    static final int SEND_TIME_LIMIT_MS = 30 * 1000;

    /** Buffer limit of the per-connection decorator, in bytes. */
    static final int SEND_BUFFER_BYTES = 5 * 1024 * 1024;

    /** Carries the OAuth callback; only the gateway sends it. */
    private static final String GATEWAY_METHOD = "command.mcp";

    /** Grace period for pool shutdown, in seconds. */
    private static final long SHUTDOWN_AWAIT_SECONDS = 2L;
    private static final Logger log = LoggerFactory.getLogger(E2AWireHandler.class);

    private final E2ADispatcher dispatcher;
    private final ExecutorService dispatchExecutor;
    private final GatewayInternalToken gatewayToken;
    private final E2AServerPush serverPush;
    private final ConcurrentMap<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

    /**
     * Create the handler without server push.
     *
     * @param dispatcher the dispatcher
     * @param dispatchExecutor pool that runs the dispatch body, null to run on the I/O thread
     */
    public E2AWireHandler(E2ADispatcher dispatcher, ExecutorService dispatchExecutor) {
        this(dispatcher, dispatchExecutor, new GatewayInternalToken(System::getenv), null);
    }

    /**
     * Create the handler.
     *
     * @param dispatcher the dispatcher
     * @param dispatchExecutor pool that runs the dispatch body, null to run on the I/O thread
     * @param gatewayToken recognises the connections of the gateway
     */
    public E2AWireHandler(E2ADispatcher dispatcher, ExecutorService dispatchExecutor,
            GatewayInternalToken gatewayToken) {
        this(dispatcher, dispatchExecutor, gatewayToken, null);
    }

    /**
     * Create the handler with server push.
     *
     * @param dispatcher the dispatcher
     * @param dispatchExecutor pool that runs the dispatch body, null to run on the I/O thread
     * @param serverPush receives each connection as a push target, null when pushes are not needed
     */
    public E2AWireHandler(E2ADispatcher dispatcher, ExecutorService dispatchExecutor,
            E2AServerPush serverPush) {
        this(dispatcher, dispatchExecutor, new GatewayInternalToken(System::getenv), serverPush);
    }

    /**
     * Create the handler.
     *
     * @param dispatcher the dispatcher
     * @param dispatchExecutor pool that runs the dispatch body, null to run on the I/O thread
     * @param gatewayToken recognises the connections of the gateway
     * @param serverPush receives each connection as a push target, null when pushes are not needed
     */
    public E2AWireHandler(E2ADispatcher dispatcher, ExecutorService dispatchExecutor,
            GatewayInternalToken gatewayToken, E2AServerPush serverPush) {
        this.dispatcher = dispatcher;
        this.dispatchExecutor = dispatchExecutor;
        this.gatewayToken = gatewayToken;
        this.serverPush = serverPush;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        WebSocketSession effective = new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS,
                SEND_BUFFER_BYTES);
        sessions.put(session.getId(), effective);
        if (serverPush != null) {
            serverPush.register(session.getId(), frame -> send(effective, frame));
        }
        send(effective, WireCodec.encodeConnectionAck());
        log.info("E2A connection established: {}", session.getId());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        WebSocketSession effective = sessions.getOrDefault(session.getId(), session);
        E2AEnvelope envelope;
        try {
            envelope = E2AEnvelope.fromMap(E2AJson.readMap(message.getPayload()));
        } catch (RuntimeException error) {
            log.warn("invalid E2A frame: {}", error.getMessage());
            send(effective, WireCodec.encode(E2AResponse.invalidJson(error.getMessage())));
            return;
        }
        E2ARequestContext context = E2ARequestContext.fromEnvelope(withRequestId(envelope));
        if (GATEWAY_METHOD.equals(context.method()) && !isGateway(session)) {
            log.warn("gateway method refused, the connection has no valid internal token, method={} request_id={}",
                    context.method(), context.requestId());
            send(effective, WireCodec.encode(E2AResponse.error(context.requestId(), "PERMISSION",
                    "gateway internal actions require a connection-level token (set " + GatewayInternalToken.VARIABLE
                            + " on both Gateway and AgentServer)", context.channel())));
            return;
        }
        Runnable body = () -> dispatcher.dispatch(context, new WebSocketChannel(effective), session.getId());
        if (dispatchExecutor == null) {
            body.run();
            return;
        }
        try {
            dispatchExecutor.execute(body);
        } catch (RejectedExecutionException rejected) {
            log.warn("dispatch pool saturated, request_id={}", context.requestId());
            send(effective, WireCodec.encode(E2AResponse.error(context.requestId(), E2AConstants.CODE_SERVER_BUSY,
                    "too many requests in flight", context.channel())));
        }
    }

    /**
     * The headers belong to the connection, unlike the channel of a request, which any client can write.
     *
     * @param session the connection as it was opened, with its handshake headers
     * @return whether the token in its headers allows the methods of the gateway
     */
    private boolean isGateway(WebSocketSession session) {
        HttpHeaders handshake = session.getHandshakeHeaders();
        return gatewayToken.accepts(handshake == null ? null : handshake.get(GatewayInternalToken.HEADER));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        if (serverPush != null) {
            serverPush.unregister(session.getId());
        }
        dispatcher.disconnect(session.getId());
        log.info("E2A connection closed: {} status={}", session.getId(), status);
    }

    /**
     * Stop the dispatch pool. Runs when the bean is destroyed.
     */
    @PreDestroy
    void shutdown() {
        if (dispatchExecutor == null) {
            return;
        }
        dispatchExecutor.shutdown();
        try {
            if (!dispatchExecutor.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                dispatchExecutor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            dispatchExecutor.shutdownNow();
        }
    }

    /** Channel that writes frames to one WebSocket connection. */
    private final class WebSocketChannel implements ResponseChannel {
        private final WebSocketSession session;

        WebSocketChannel(WebSocketSession session) {
            this.session = session;
        }

        @Override
        public void send(E2AResponse response) {
            if (!session.isOpen()) {
                return;
            }
            E2AWireHandler.this.send(session, WireCodec.encode(response));
        }

        @Override
        public void close() {
            // The connection stays open; it carries the next request.
        }
    }

    private void send(WebSocketSession session, String frame) {
        try {
            session.sendMessage(new TextMessage(frame));
        } catch (SessionLimitExceededException limit) {
            log.warn("send buffer exceeded, closing connection: {}", limit.getMessage());
            closeDelegate(session, limit);
        } catch (Exception error) {
            log.warn("send failed: {}", error.getMessage());
        }
    }

    private void closeDelegate(WebSocketSession session, SessionLimitExceededException limit) {
        if (session instanceof ConcurrentWebSocketSessionDecorator decorator) {
            try {
                decorator.getDelegate().close(limit.getStatus());
            } catch (Exception closeError) {
                limit.addSuppressed(closeError);
            }
        }
    }

    private static E2AEnvelope withRequestId(E2AEnvelope envelope) {
        if (envelope.requestId() != null && !envelope.requestId().isBlank()) {
            return envelope;
        }
        return new E2AEnvelope(envelope.protocolVersion(), UUID.randomUUID().toString(), envelope.sessionId(),
                envelope.channel(), envelope.userId(), envelope.method(), envelope.params(), envelope.isStream(),
                envelope.timestamp(), envelope.identityOrigin(), envelope.provenance(), envelope.channelContext());
    }
}
