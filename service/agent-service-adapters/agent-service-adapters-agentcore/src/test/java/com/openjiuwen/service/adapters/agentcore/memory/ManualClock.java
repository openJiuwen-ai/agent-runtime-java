/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable time source for deterministic tests.
 *
 * @since 0.1.0
 */
public final class ManualClock {
    private final AtomicReference<Instant> current;
    private final ZoneId preferredZone;

    public ManualClock(Instant initial) {
        this(initial, ZoneOffset.UTC);
    }

    public ManualClock(Instant initial, ZoneId preferredZone) {
        current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
        this.preferredZone = Objects.requireNonNull(preferredZone, "preferredZone");
    }

    public void elapse(Duration duration) {
        Duration amount = Objects.requireNonNull(duration, "duration");
        current.updateAndGet(value -> value.plus(amount));
    }

    public Clock asClock() {
        return new TimeZoneView(current, preferredZone);
    }

    private static final class TimeZoneView extends Clock {
        private final AtomicReference<Instant> source;
        private final ZoneId zone;

        private TimeZoneView(AtomicReference<Instant> source, ZoneId zone) {
            this.source = source;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId requestedZone) {
            return new TimeZoneView(source, Objects.requireNonNull(requestedZone, "requestedZone"));
        }

        @Override
        public Instant instant() {
            return source.get();
        }
    }
}
