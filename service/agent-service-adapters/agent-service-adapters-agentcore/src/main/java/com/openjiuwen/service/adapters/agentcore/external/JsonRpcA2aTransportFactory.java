/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.external;

import com.openjiuwen.extensions.a2a.A2AClient;
import com.openjiuwen.extensions.a2a.JsonRpcA2aClientFactory;

/**
 * JSON-RPC over HTTP transport for Core's {@link A2AClient}.
 *
 * <p>The transport itself lives in Core as its default client factory and speaks the method names of the
 * A2A protocol: {@code message/send}, {@code message/stream}, {@code tasks/get} and {@code tasks/cancel}.
 * This class keeps the name under which the Service layer has always supplied the transport.</p>
 *
 * @since 0.1.2
 */
public final class JsonRpcA2aTransportFactory implements A2AClient.A2AClientFactory {
    private final JsonRpcA2aClientFactory delegate = new JsonRpcA2aClientFactory();

    @Override
    public A2AClient.A2AClientTransport create(A2AClient.ClientConfig config, Object card) {
        return delegate.create(config, card);
    }
}
