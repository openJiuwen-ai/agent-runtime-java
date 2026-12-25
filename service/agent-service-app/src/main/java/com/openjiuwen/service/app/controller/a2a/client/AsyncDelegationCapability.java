/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a.client;

import java.util.Objects;

/**
 * Assembly declaration binding asynchronous delegation capability to the
 * exact {@link RemoteAgentCaller} bean selected by Runtime.
 *
 * <p>Register a bean of this type during assembly with the final caller bean
 * instance. Runtime checks the binding once while creating the A2A serve
 * orchestrator; it is not consulted on individual calls. A capability bean
 * bound to a different caller does not authorize async delegation. This type
 * is app-internal and not part of {@code agent-service-spec}.</p>
 *
 * @since 0.1.6
 */
public final class AsyncDelegationCapability {
    private final RemoteAgentCaller caller;

    /**
     * Binds async delegation capability to a caller bean instance.
     *
     * @param caller final caller bean selected for the runtime
     */
    public AsyncDelegationCapability(RemoteAgentCaller caller) {
        this.caller = Objects.requireNonNull(caller, "caller");
    }

    /**
     * Returns whether this declaration is bound to the selected caller.
     *
     * @param candidate caller selected by Runtime
     * @return true when this capability was declared for that exact caller instance
     */
    public boolean matches(RemoteAgentCaller candidate) {
        return caller == candidate;
    }
}
