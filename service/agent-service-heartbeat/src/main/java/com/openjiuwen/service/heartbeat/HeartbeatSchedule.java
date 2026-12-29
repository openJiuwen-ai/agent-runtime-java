/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import com.openjiuwen.runtime.scheduler.cron.CronExpressionException;
import com.openjiuwen.runtime.scheduler.cron.StandardCronExpression;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Heartbeat schedule value object mirroring Python {@code HeartbeatSchedule}.
 *
 * @since 0.1.6
 */
public final class HeartbeatSchedule {
    /** Interval schedule type. */
    public static final String INTERVAL = "interval";

    /** Cron schedule type. */
    public static final String CRON = "cron";

    /** One-shot schedule type. */
    public static final String ONCE = "once";

    /** Default timezone. */
    public static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    /** Minimum interval seconds. */
    public static final int MIN_INTERVAL_SECONDS = 60;

    private final String type;
    private final Integer intervalSeconds;
    private final String cronExpr;
    private final String timezone;
    private final Double runAt;

    private HeartbeatSchedule(String type, Integer intervalSeconds, String cronExpr, String timezone, Double runAt) {
        this.type = type;
        this.intervalSeconds = intervalSeconds;
        this.cronExpr = cronExpr;
        this.timezone = timezone;
        this.runAt = runAt;
    }

    /**
     * Parses and validates a schedule map.
     *
     * @param data schedule map
     * @param defaultTimezone fallback timezone
     * @return validated schedule
     */
    public static HeartbeatSchedule fromMap(Map<String, Object> data, String defaultTimezone) {
        if (data == null) {
            throw new IllegalArgumentException("schedule must be object");
        }
        String stype = str(data.get("type")).trim();
        if (!INTERVAL.equals(stype) && !CRON.equals(stype) && !ONCE.equals(stype)) {
            throw new IllegalArgumentException(
                    "invalid schedule.type '" + stype + "'. Valid: interval, cron, once");
        }
        if (INTERVAL.equals(stype)) {
            return parseInterval(data);
        }
        if (CRON.equals(stype)) {
            return parseCron(data, defaultTimezone);
        }
        return parseOnce(data);
    }

    private static HeartbeatSchedule parseInterval(Map<String, Object> data) {
        Object raw = data.get("interval_seconds");
        if (raw == null) {
            throw new IllegalArgumentException("schedule.interval_seconds is required for interval type");
        }
        int interval;
        try {
            interval = raw instanceof Number number ? number.intValue()
                    : Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("schedule.interval_seconds must be int");
        }
        if (interval < MIN_INTERVAL_SECONDS) {
            throw new IllegalArgumentException(
                    "schedule.interval_seconds must be at least " + MIN_INTERVAL_SECONDS);
        }
        return new HeartbeatSchedule(INTERVAL, interval, null, null, null);
    }

    private static HeartbeatSchedule parseCron(Map<String, Object> data, String defaultTimezone) {
        String expr = str(data.get("cron_expr")).trim();
        if (expr.isEmpty()) {
            throw new IllegalArgumentException("schedule.cron_expr is required for cron type");
        }
        String tz = str(data.get("timezone")).trim();
        if (tz.isEmpty()) {
            tz = defaultTimezone == null || defaultTimezone.isBlank() ? DEFAULT_TIMEZONE : defaultTimezone;
        }
        validateTimezone(tz);
        try {
            StandardCronExpression.parse(expr);
        } catch (CronExpressionException exception) {
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }
        return new HeartbeatSchedule(CRON, null, expr, tz, null);
    }

    private static HeartbeatSchedule parseOnce(Map<String, Object> data) {
        Object rawRunAt = data.get("run_at");
        if (rawRunAt == null) {
            throw new IllegalArgumentException("schedule.run_at is required for once type");
        }
        double runAt;
        if (rawRunAt instanceof Number number) {
            runAt = number.doubleValue();
        } else {
            try {
                runAt = Double.parseDouble(String.valueOf(rawRunAt).trim());
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("schedule.run_at must be number");
            }
        }
        return new HeartbeatSchedule(ONCE, null, null, null, runAt);
    }

    /**
     * Validates an IANA timezone.
     *
     * @param value timezone text
     */
    public static void validateTimezone(String value) {
        try {
            ZoneId.of(value);
        } catch (DateTimeException exception) {
            throw new IllegalArgumentException("invalid timezone '" + value + "': " + exception.getMessage(),
                    exception);
        }
    }

    /**
     * Serializes to Python {@code to_dict()} shape.
     *
     * @return map with type-specific fields
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", type);
        if (INTERVAL.equals(type)) {
            map.put("interval_seconds", intervalSeconds);
        } else if (CRON.equals(type)) {
            map.put("cron_expr", cronExpr);
            map.put("timezone", timezone);
        } else {
            map.put("run_at", runAt);
        }
        return map;
    }

    public String type() {
        return type;
    }

    public Integer intervalSeconds() {
        return intervalSeconds;
    }

    public String cronExpr() {
        return cronExpr;
    }

    public String timezone() {
        return timezone;
    }

    public Double runAt() {
        return runAt;
    }

    /**
     * Returns a copy with the cron timezone replaced.
     *
     * @param newTimezone timezone
     * @return schedule copy
     */
    public HeartbeatSchedule withTimezone(String newTimezone) {
        if (CRON.equals(type)) {
            validateTimezone(newTimezone);
            return new HeartbeatSchedule(type, intervalSeconds, cronExpr, newTimezone, runAt);
        }
        return this;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
