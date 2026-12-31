/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.goal;

import java.time.Clock;

/**
 * The goal service with its contexts in the memory of the process. Nothing survives a restart.
 *
 * @since 0.1.6
 */
public final class InMemoryGoalService extends DefaultGoalService {
    /**
     * Creates a service that uses the system clock.
     */
    public InMemoryGoalService() {
        super();
    }

    /**
     * Creates a service that uses the given clock.
     *
     * @param clock clock used for timestamps
     */
    public InMemoryGoalService(Clock clock) {
        super(new InMemoryGoalStore(), clock);
    }
}
