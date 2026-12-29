/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Port of manager_server/core/skill_upload/retention.py.
 *
 * <p>Enterprise skill upload approval: package retention period. Shares the same environment variable with
 * AgentServer; both sides must be configured identically. Like Python, the variable is read on every call
 * ({@code os.getenv}), not cached.
 *
 * @since 2026-12-18
 */
@Component
public class Retention {
    /** Environment variable holding the retention period in days. */
    public static final String RETENTION_DAYS_ENV = "SKILL_UPLOAD_RETENTION_DAYS";

    /** Default retention period in days. */
    public static final int DEFAULT_RETENTION_DAYS = 7;

    private static final int MIN_RETENTION_DAYS = 1;

    private static final Logger LOG = LoggerFactory.getLogger(Retention.class);

    private final UnaryOperator<String> lookup;
    private final Clock clock;

    /**
     * Spring constructor: reads the variable through the Spring {@link Environment}.
     *
     * @param environment Spring environment (environment variables and imported {@code .env})
     */
    @Autowired
    public Retention(Environment environment) {
        this(environment::getProperty, Clock.systemUTC());
    }

    /**
     * Test / standalone constructor.
     *
     * @param lookup environment lookup returning {@code null} for unset variables
     * @param clock time source
     */
    public Retention(UnaryOperator<String> lookup, Clock clock) {
        this.lookup = Objects.requireNonNull(lookup, "lookup");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Retention days (Python {@code retention_days}): default 7; values below 1 or unparsable values fall back to
     * the default; there is no upper bound.
     *
     * @return retention days
     */
    public long retentionDays() {
        String value = lookup.apply(RETENTION_DAYS_ENV);
        String raw = value == null ? "" : value.strip();
        if (raw.isEmpty()) {
            return DEFAULT_RETENTION_DAYS;
        }
        long days;
        try {
            days = Long.parseLong(raw.replace("_", ""));
        } catch (NumberFormatException exc) {
            LOG.warn("invalid_retention_days value={}", raw);
            return DEFAULT_RETENTION_DAYS;
        }
        if (raw.startsWith("_") || raw.endsWith("_") || raw.contains("__")) {
            // Python int() rejects misplaced underscores.
            LOG.warn("invalid_retention_days value={}", raw);
            return DEFAULT_RETENTION_DAYS;
        }
        if (days < MIN_RETENTION_DAYS) {
            LOG.warn("retention_days_below_minimum value={}", raw);
            return DEFAULT_RETENTION_DAYS;
        }
        return days;
    }

    /**
     * Package expiry (Python {@code package_expires_at}): {@code min(now, staged_at) + TTL}, so the client can only
     * make an order expire earlier, never later.
     *
     * @param value staged_at as datetime or ISO text; unparsable or empty values are ignored
     * @return expiry instant
     */
    public Instant packageExpiresAt(Object value) {
        return packageExpiresAt(value, null);
    }

    /**
     * Package expiry with an explicit "now" (Python keyword {@code now}).
     *
     * @param value staged_at as datetime or ISO text
     * @param now current time, {@code null} to use the clock
     * @return expiry instant
     */
    public Instant packageExpiresAt(Object value, Instant now) {
        Instant base = now != null ? now : clock.instant();
        Optional<Instant> stagedAt = parseTime(value);
        if (stagedAt.isPresent() && stagedAt.get().isBefore(base)) {
            base = stagedAt.get();
        }
        return base.plus(Duration.ofDays(retentionDays()));
    }

    /**
     * Python {@code _parse_time}: datetime instances pass through, truthy values are parsed as ISO text, naive
     * values are UTC.
     *
     * @param value value
     * @return parsed instant, empty when missing or invalid
     */
    static Optional<Instant> parseTime(Object value) {
        if (value instanceof Instant) {
            return Optional.of((Instant) value);
        }
        if (value instanceof OffsetDateTime) {
            return Optional.of(((OffsetDateTime) value).toInstant());
        }
        if (value instanceof ZonedDateTime) {
            return Optional.of(((ZonedDateTime) value).toInstant());
        }
        if (value instanceof LocalDateTime) {
            return Optional.of(((LocalDateTime) value).toInstant(ZoneOffset.UTC));
        }
        if (value instanceof Date) {
            return Optional.of(((Date) value).toInstant());
        }
        if (!Approval.truthy(value)) {
            return Optional.empty();
        }
        return Approval.parseIsoInstant(Approval.pyStr(value).strip());
    }
}
