/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Port of identity_center/schemas/federation_schemas.py {@code FederationConnectionsOut}.
 *
 * @param connections available federation connections
 * @since 2026-12-18
 */
public record FederationConnectionsOut(List<FederationConnectionOut> connections) {
    /**
     * Canonical constructor; copies the list.
     *
     * @param connections connections (null is treated as empty)
     */
    public FederationConnectionsOut {
        connections = connections == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(connections));
    }
}
