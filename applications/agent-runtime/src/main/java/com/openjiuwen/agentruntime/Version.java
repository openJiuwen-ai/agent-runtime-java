/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/__init__.py.
 *
 * <p>agent-runtime session orchestration service (Session Manager + Resource Manager, two modules in one app).
 * The Python package re-exports {@code errors}; in Java the error types live in this package directly.
 *
 * @since 2026-12-18
 */
public final class Version {
    /** Python {@code __version__}. */
    public static final String VERSION = "0.1.0";

    private Version() {
    }
}
