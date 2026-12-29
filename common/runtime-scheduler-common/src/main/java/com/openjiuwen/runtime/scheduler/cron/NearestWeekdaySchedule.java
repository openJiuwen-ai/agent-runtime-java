/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.scheduler.cron;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Fallback next-fire evaluator for the croniter day-of-month {@code W}
 * (nearest weekday) syntax, which cron-utils can parse but cannot evaluate
 * safely for short months such as {@code 31W} in February.
 *
 * @since 0.1.6
 */
final class NearestWeekdaySchedule {
    private static final int MAX_SEARCH_YEARS = 130;

    private final List<Integer> seconds;
    private final List<Integer> minutes;
    private final List<Integer> hours;
    private final List<Integer> months;
    private final List<Integer> years;
    private final int nearestWeekday;

    private NearestWeekdaySchedule(List<Integer> seconds, List<Integer> minutes, List<Integer> hours,
            List<Integer> months, List<Integer> years, int nearestWeekday) {
        this.seconds = seconds;
        this.minutes = minutes;
        this.hours = hours;
        this.months = months;
        this.years = years;
        this.nearestWeekday = nearestWeekday;
    }

    /**
     * Builds a nearest-weekday schedule from a prepared 7-field expression.
     *
     * @param prepared validated prepared expression
     * @return schedule
     */
    static NearestWeekdaySchedule parse(String prepared) {
        String[] fields = prepared.split("\\s+");
        int day = Integer.parseInt(fields[3].substring(0, fields[3].length() - 1));
        return new NearestWeekdaySchedule(
                parseValues(fields[0], 0, 59),
                parseValues(fields[1], 0, 59),
                parseValues(fields[2], 0, 23),
                parseValues(fields[4], 1, 12),
                parseValues(fields[6], 1970, 2099),
                day);
    }

    /**
     * Computes the next fire instant strictly after {@code after}.
     *
     * @param after base instant
     * @param zone time zone
     * @return next fire instant
     */
    Optional<Instant> nextFireTime(Instant after, ZoneId zone) {
        LocalDateTime baseLocal = ZonedDateTime.ofInstant(after, zone).toLocalDateTime();
        LocalDate baseDate = baseLocal.toLocalDate();
        int startYear = baseLocal.getYear();
        int endYear = startYear + MAX_SEARCH_YEARS;
        for (int year = startYear; year <= endYear; year++) {
            if (!years.contains(year)) {
                continue;
            }
            for (int month : months) {
                LocalDate date = LocalDate.of(year, month, nearestWeekday(year, month, nearestWeekday));
                if (date.isBefore(baseDate)) {
                    continue;
                }
                Optional<Instant> candidate = earliestOnDate(date, baseLocal, after, zone);
                if (candidate.isPresent()) {
                    return candidate;
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Instant> earliestOnDate(LocalDate date, LocalDateTime baseLocal, Instant after, ZoneId zone) {
        boolean isSameDate = date.equals(baseLocal.toLocalDate());
        for (int hour : hours) {
            if (isSameDate && hour < baseLocal.getHour()) {
                continue;
            }
            for (int minute : minutes) {
                if (isSameDate && hour == baseLocal.getHour() && minute < baseLocal.getMinute()) {
                    continue;
                }
                Optional<Instant> match = firstOnMinute(date, hour, minute, after, zone);
                if (match.isPresent()) {
                    return match;
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Instant> firstOnMinute(LocalDate date, int hour, int minute, Instant after, ZoneId zone) {
        LocalDateTime baseLocal = ZonedDateTime.ofInstant(after, zone).toLocalDateTime();
        boolean isSameDate = date.equals(baseLocal.toLocalDate());
        for (int second : seconds) {
            if (isSameDate && hour == baseLocal.getHour() && minute == baseLocal.getMinute()
                    && second <= baseLocal.getSecond()) {
                continue;
            }
            LocalDateTime local = LocalDateTime.of(date, LocalTime.of(hour, minute, second));
            if (!local.isAfter(baseLocal)) {
                continue;
            }
            ZonedDateTime zoned = local.atZone(zone);
            if (!zoned.toLocalDateTime().equals(local)) {
                continue;
            }
            Instant instant = zoned.toInstant();
            if (!instant.isAfter(after)) {
                zoned = zoned.withLaterOffsetAtOverlap();
                instant = zoned.toInstant();
            }
            if (instant.isAfter(after) && zoned.toLocalDateTime().equals(local)) {
                return Optional.of(instant);
            }
        }
        return Optional.empty();
    }

    private static int nearestWeekday(int year, int month, int day) {
        int lastDay = YearMonth.of(year, month).lengthOfMonth();
        int clamped = Math.min(day, lastDay);
        DayOfWeek weekday = LocalDate.of(year, month, clamped).getDayOfWeek();
        if (weekday == DayOfWeek.SATURDAY) {
            return clamped > 1 ? clamped - 1 : clamped + 2;
        }
        if (weekday == DayOfWeek.SUNDAY) {
            return clamped < lastDay ? clamped + 1 : clamped - 2;
        }
        return clamped;
    }

    private static List<Integer> parseValues(String field, int min, int max) {
        TreeSet<Integer> values = new TreeSet<>();
        for (String token : field.split(",")) {
            String item = token.trim();
            String base = item;
            int step = 1;
            int slash = item.indexOf('/');
            if (slash >= 0) {
                base = item.substring(0, slash);
                step = Integer.parseInt(item.substring(slash + 1));
            }
            if ("*".equals(base)) {
                addRange(values, min, max, step);
                continue;
            }
            int dash = base.indexOf('-');
            if (dash >= 0) {
                int start = Integer.parseInt(base.substring(0, dash));
                int end = Integer.parseInt(base.substring(dash + 1));
                addRange(values, start, end, step);
                continue;
            }
            int value = Integer.parseInt(base);
            if (slash >= 0) {
                addRange(values, value, max, step);
            } else {
                values.add(value);
            }
        }
        return new ArrayList<>(values);
    }

    private static void addRange(TreeSet<Integer> values, int start, int end, int step) {
        for (int value = start; value <= end; value += step) {
            values.add(value);
        }
    }
}
