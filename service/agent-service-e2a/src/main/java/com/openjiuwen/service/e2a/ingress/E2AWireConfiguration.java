/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import com.openjiuwen.service.e2a.dispatch.E2ADispatchConfiguration;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * Registers the WebSocket endpoint of the personal edition.
 *
 * <p>Active when the servlet WebSocket stack is present and a dispatcher exists, which is the case when the
 * application supplies a request handler. The dispatcher and its frame writer come from
 * {@link E2ADispatchConfiguration}.
 *
 * <p>The registration is a separate bean rather than a task of this configuration: Spring creates the
 * configuration class instance itself, so a configuration that both produces a bean and needs that bean in its
 * constructor would ask for itself while it is still being created.
 *
 * @since 2026-12-18
 */
@AutoConfiguration
@AutoConfigureAfter(E2ADispatchConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(name = "org.springframework.web.socket.WebSocketHandler")
@ConditionalOnBean(E2ADispatcher.class)
@EnableWebSocket
public class E2AWireConfiguration {
    /** Path the gateway connects to. */
    public static final String WS_PATH = "/ws";

    /** Threads that run dispatch bodies. Follows the private repository's pool size. */
    public static final int DISPATCH_POOL_SIZE = 4;

    /** Largest inbound text frame accepted from the gateway, matching the gateway E2A WS limit. */
    private static final int MAX_MESSAGE_BUFFER_BYTES = 16 * 1024 * 1024;
    private static final Logger log = LoggerFactory.getLogger(E2AWireConfiguration.class);

    /**
     * Raises the servlet container's WebSocket text frame buffer so payloads accepted by the gateway
     * (up to its 8MB E2A WebSocket limit) are not rejected with a 1009 close.
     *
     * @return the servlet container configuration bean
     */
    @Bean
    @ConditionalOnMissingBean
    public ServletServerContainerFactoryBean e2aWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(MAX_MESSAGE_BUFFER_BYTES);
        container.setMaxBinaryMessageBufferSize(MAX_MESSAGE_BUFFER_BYTES);
        return container;
    }

    /**
     * Create the WebSocket handler and its dispatch pool.
     *
     * @return the push registry the gateway connections are registered with
     */
    @Bean
    @ConditionalOnMissingBean
    public E2AServerPush e2aServerPush() {
        return new E2AServerPush();
    }

    /**
     * Create the WebSocket handler and its dispatch pool.
     *
     * @param dispatcher the shared dispatcher
     * @param gatewayToken recognises the gateway; without such a bean the process environment holds the secret
     * @param serverPush registry that receives each gateway connection
     * @return the handler
     */
    @Bean
    public E2AWireHandler e2aWireHandler(E2ADispatcher dispatcher,
            ObjectProvider<GatewayInternalToken> gatewayToken, E2AServerPush serverPush) {
        log.info("E2A WebSocket endpoint registered at path={}", WS_PATH);
        return new E2AWireHandler(dispatcher, E2AExecutors.fixedPool("e2a-dispatch-", DISPATCH_POOL_SIZE),
                gatewayToken.getIfAvailable(() -> new GatewayInternalToken(System::getenv)), serverPush);
    }

    /**
     * Registers the handler on the WebSocket path.
     *
     * @param handler the WebSocket handler
     * @return the registrar collected by the WebSocket configuration
     */
    @Bean
    public WebSocketConfigurer e2aWebSocketRegistrar(E2AWireHandler handler) {
        return registry -> registry.addHandler(handler, WS_PATH).setAllowedOrigins("*");
    }
}
