/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import java.util.List;

/**
 * Port of manager_server/start_services.py (dataclass {@code ServiceLaunchPlan}).
 *
 * @param key service key ({@code manager-api} / {@code manager-ui})
 * @param argv command line of the child process
 * @since 2026-12-18
 */
public record ServiceLaunchPlan(String key, List<String> argv) {
    /**
     * Freezes the command line.
     */
    public ServiceLaunchPlan {
        argv = List.copyOf(argv);
    }
}
