/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.time.Instant;

/**
 * Port of foundation/audit/clock.py (LocalClock): the only time source in this phase is the local
 * clock (NTP is not consumed).
 *
 * @since 2026-12-18
 */
public class LocalClock {
    private final java.time.Clock clock;

    /**
     * Uses the system UTC clock.
     */
    public LocalClock() {
        this(java.time.Clock.systemUTC());
    }

    /**
     * Uses the given clock (tests).
     *
     * @param clock time source
     */
    public LocalClock(java.time.Clock clock) {
        this.clock = clock;
    }

    /**
     * Current Unix time in seconds with sub-second precision (Python {@code time.time()}).
     *
     * @return seconds since the epoch
     */
    public double now() {
        Instant instant = clock.instant();
        return instant.getEpochSecond() + instant.getNano() / 1_000_000_000.0;
    }
}
