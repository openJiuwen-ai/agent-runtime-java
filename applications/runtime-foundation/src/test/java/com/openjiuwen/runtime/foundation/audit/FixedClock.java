/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Test clock returning a fixed Unix time (Python {@code _FixedClock}).
 *
 * @since 2026-12-18
 */
final class FixedClock extends LocalClock {
    private final double ts;

    FixedClock(double ts) {
        this.ts = ts;
    }

    @Override
    public double now() {
        return ts;
    }
}
