/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

/**
 * Port of identity_center/schemas/federation_schemas.py {@code FederationConnectionOut}.
 *
 * @param connectionId connection id
 * @param name display name of the connection
 * @param flow login flow, Python default {@code "server_code"}
 * @since 2026-12-18
 */
public record FederationConnectionOut(String connectionId, String name, String flow) {
    /** Python default of {@code flow}. */
    public static final String DEFAULT_FLOW = "server_code";

    /**
     * Canonical constructor; applies the {@code flow} default when absent.
     *
     * @param connectionId connection id
     * @param name name
     * @param flow flow or null for the default
     */
    public FederationConnectionOut {
        if (flow == null) {
            flow = DEFAULT_FLOW;
        }
    }

    /**
     * Creates a connection entry with the default flow.
     *
     * @param connectionId connection id
     * @param name name
     */
    public FederationConnectionOut(String connectionId, String name) {
        this(connectionId, name, DEFAULT_FLOW);
    }
}
