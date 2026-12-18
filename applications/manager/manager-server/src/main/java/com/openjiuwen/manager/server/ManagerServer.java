/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

/**
 * Port of manager_server/__init__.py.
 *
 * <p>JiuwenClaw Manager: the EE management-plane service. Python additionally tries to make the
 * {@code jiuwenclaw} package importable at import time (only needed for local provisioning that spawns
 * gateway/agent subprocesses, tolerated when missing); that is a Python {@code sys.path} concern with no Java
 * counterpart.
 *
 * @since 2026-12-18
 */
public final class ManagerServer {
    /** Service version ({@code __version__}). */
    public static final String VERSION = "0.1.0";

    private ManagerServer() {
    }
}
