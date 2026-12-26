/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/visualization_api.py.
 *
 * <p>Internal signal of the visualization endpoints that is rendered as 404 (Python {@code _VisualizationNotFound}) with the body
 * {@code {"ok": false, "detail": <message>}}.
 */
class VisualizationNotFound extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the signal.
     *
     * @param message detail text returned to the caller
     */
    VisualizationNotFound(String message) {
        super(message);
    }
}
