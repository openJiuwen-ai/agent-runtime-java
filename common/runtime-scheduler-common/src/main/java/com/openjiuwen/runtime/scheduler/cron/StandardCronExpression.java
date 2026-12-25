/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.scheduler.cron;

import com.cronutils.model.Cron;
import com.cronutils.model.definition.CronDefinition;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python-compatible cron expression adapter.
 *
 * <p>Python Gateway accepts either a standard 5-field expression
 * ({@code minute hour day month day-of-week}), which is normalized to the
 * 7-field form {@code 0 <5 fields> *}, or an explicit 7-field expression
 * ({@code second minute hour day month day-of-week year}). Evaluation follows
 * croniter's {@code second_at_beginning=True} semantics: day-of-week uses
 * {@code 0-6} (Sunday=0), day/day-of-week both restricted uses OR semantics,
 * {@code ?} is a wildcard in day/day-of-week, day supports {@code L}/{@code W},
 * and day-of-week supports {@code #} and last-weekday syntax {@code L<dow>}.</p>
 *
 * @since 0.1.5
 */
public final class StandardCronExpression {
    private static final int FIELD_COUNT = 7;
    private static final int MAX_PREVIEW_COUNT = 50;
    private static final int MAX_SEARCH_YEARS = 130;
    private static final int SECOND_INDEX = 0;
    private static final int MINUTE_INDEX = 1;
    private static final int HOUR_INDEX = 2;
    private static final int DAY_INDEX = 3;
    private static final int MONTH_INDEX = 4;
    private static final int DOW_INDEX = 5;
    private static final int YEAR_INDEX = 6;
    private static final int MINUTE_MIN = 0;
    private static final int MINUTE_MAX = 59;
    private static final int HOUR_MIN = 0;
    private static final int HOUR_MAX = 23;
    private static final int DAY_MIN = 1;
    private static final int DAY_MAX = 31;
    private static final int MONTH_MIN = 1;
    private static final int MONTH_MAX = 12;
    private static final int DOW_MIN = 0;
    private static final int DOW_MAX = 6;
    private static final int YEAR_MIN = 1970;
    private static final int YEAR_MAX = 2099;
    private static final Pattern DAY_NEAREST_WEEKDAY = Pattern.compile("^(?:(\\d+)W|W(\\d+))$");
    private static final Pattern DOW_LAST = Pattern.compile("^L([0-6])$");
    private static final Pattern DOW_LAST_NUMERIC = Pattern.compile("^([0-6])L$");
    private static final Pattern DOW_NTH = Pattern.compile("^([0-6]|SUN|MON|TUE|WED|THU|FRI|SAT)#([1-5])$");
    private static final Map<String, Integer> MONTH_ALPHAS = Map.ofEntries(
            Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3), Map.entry("APR", 4),
            Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12));
    private static final Map<String, Integer> DOW_ALPHAS = Map.of(
            "SUN", 0, "MON", 1, "TUE", 2, "WED", 3, "THU", 4, "FRI", 5, "SAT", 6);
    private static final CronDefinition PYTHON_DEFINITION = CronDefinitionBuilder.defineCron()
            .withSeconds().withValidRange(MINUTE_MIN, MINUTE_MAX).withStrictRange().and()
            .withMinutes().withValidRange(MINUTE_MIN, MINUTE_MAX).withStrictRange().and()
            .withHours().withValidRange(HOUR_MIN, HOUR_MAX).withStrictRange().and()
            .withDayOfMonth().withValidRange(DAY_MIN, DAY_MAX).supportsL().supportsW()
            .supportsQuestionMark().and()
            .withMonth().withValidRange(MONTH_MIN, MONTH_MAX).and()
            .withDayOfWeek().withValidRange(DOW_MIN, DOW_MAX).withMondayDoWValue(1)
            .supportsHash().supportsL().supportsQuestionMark().and()
            .withYear().withValidRange(YEAR_MIN, YEAR_MAX).withStrictRange().and()
            .instance();
    private static final CronParser PARSER = new CronParser(PYTHON_DEFINITION);

    private final String raw;
    private final String normalized;
    private final List<ExecutionTime> executionTimes;
    private final List<NearestWeekdaySchedule> nearestWeekdaySchedules;

    private StandardCronExpression(String raw, String normalized, List<ExecutionTime> executionTimes,
            List<NearestWeekdaySchedule> nearestWeekdaySchedules) {
        this.raw = raw;
        this.normalized = normalized;
        this.executionTimes = executionTimes;
        this.nearestWeekdaySchedules = nearestWeekdaySchedules;
    }

    /**
     * Parses and validates a 5-field or 7-field cron expression.
     *
     * @param expression raw expression text
     * @return parsed expression
     * @throws CronExpressionException when the expression is not valid Python cron syntax
     */
    public static StandardCronExpression parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new CronExpressionException("cron_expr must have 5 or 7 fields, got 0 fields. "
                    + "5-field: minute hour day month dow. "
                    + "7-field (Quartz): second minute hour day month dow year.");
        }
        String trimmed = expression.trim();
        String[] inputFields = trimmed.split("\\s+");
        String[] fields;
        String normalized;
        if (inputFields.length == 5) {
            fields = new String[] {"0", inputFields[0], inputFields[1], inputFields[2],
                inputFields[3], inputFields[4], "*"};
            // Python prepends/appends to the trimmed text and keeps the caller's inner spacing.
            normalized = "0 " + trimmed + " *";
        } else if (inputFields.length == FIELD_COUNT) {
            fields = inputFields;
            normalized = trimmed;
        } else {
            throw new CronExpressionException(
                    "cron_expr must have 5 or 7 fields, got " + inputFields.length
                            + " fields. 5-field: minute hour day month dow. "
                            + "7-field (Quartz): second minute hour day month dow year.");
        }
        List<String> executionExpressions = buildExecutionExpressions(fields, trimmed);
        List<ExecutionTime> times = new ArrayList<>(executionExpressions.size());
        List<NearestWeekdaySchedule> weekdaySchedules = new ArrayList<>();
        for (String prepared : executionExpressions) {
            Cron cron = parseCron(prepared, trimmed);
            String[] preparedFields = prepared.split("\\s+");
            if (preparedFields[DAY_INDEX].indexOf('W') >= 0) {
                weekdaySchedules.add(NearestWeekdaySchedule.parse(prepared));
            } else {
                times.add(ExecutionTime.forCron(cron));
            }
        }
        return new StandardCronExpression(trimmed, normalized, times, weekdaySchedules);
    }

    /**
     * Returns the raw expression passed to {@link #parse(String)}.
     *
     * @return raw expression text
     */
    public String raw() {
        return raw;
    }

    /**
     * Returns the normalized 7-field expression.
     *
     * @return normalized expression text
     */
    public String normalized() {
        return normalized;
    }

    /**
     * Computes the next fire time strictly after the given instant.
     *
     * @param after base instant
     * @param zone time zone used to interpret the expression
     * @return next fire instant, or empty when no future occurrence exists
     */
    public Optional<Instant> nextFireTime(Instant after, ZoneId zone) {
        ZonedDateTime base = ZonedDateTime.ofInstant(after, zone);
        Optional<Instant> best = Optional.empty();
        for (ExecutionTime executionTime : executionTimes) {
            Optional<Instant> candidate = nextForSingle(executionTime, after, base, zone);
            if (candidate.isPresent() && (best.isEmpty() || candidate.get().isBefore(best.get()))) {
                best = candidate;
            }
        }
        for (NearestWeekdaySchedule schedule : nearestWeekdaySchedules) {
            Optional<Instant> candidate = schedule.nextFireTime(after, zone);
            if (candidate.isPresent() && (best.isEmpty() || candidate.get().isBefore(best.get()))) {
                best = candidate;
            }
        }
        return best;
    }

    /**
     * Computes up to {@code count} fire times strictly after the given instant.
     *
     * @param after base instant
     * @param zone time zone used to interpret the expression
     * @param count maximum number of occurrences, clamped to 1..50
     * @return ordered fire times; empty when no future occurrence exists
     */
    public List<Instant> nextFireTimes(Instant after, ZoneId zone, int count) {
        int limit = Math.max(1, Math.min(count, MAX_PREVIEW_COUNT));
        List<Instant> result = new ArrayList<>(limit);
        Instant cursor = after;
        for (int i = 0; i < limit; i++) {
            Optional<Instant> next = nextFireTime(cursor, zone);
            if (next.isEmpty()) {
                break;
            }
            Instant fireAt = next.get();
            if (!fireAt.isAfter(cursor)) {
                break;
            }
            result.add(fireAt);
            cursor = fireAt;
        }
        return result;
    }

    /**
     * Computes the next fire time for a job, returning empty when the search
     * horizon of {@value #MAX_SEARCH_YEARS} years is exceeded.
     *
     * @param after base instant
     * @param zone time zone used to interpret the expression
     * @return next fire instant or empty
     */
    public Optional<Instant> nextFireTimeWithinHorizon(Instant after, ZoneId zone) {
        Optional<Instant> next = nextFireTime(after, zone);
        Instant horizon = after.atZone(zone).plusYears(MAX_SEARCH_YEARS).toInstant();
        if (next.isPresent() && next.get().isAfter(horizon)) {
            return Optional.empty();
        }
        return next;
    }

    private static Optional<Instant> nextForSingle(ExecutionTime executionTime, Instant after,
            ZonedDateTime base, ZoneId zone) {
        Optional<ZonedDateTime> next = executionTime.nextExecution(base);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        Instant candidate = next.get().toInstant();
        if (!candidate.isAfter(after)) {
            Optional<ZonedDateTime> retry = executionTime.nextExecution(
                    ZonedDateTime.ofInstant(candidate.plusSeconds(1), zone));
            if (retry.isEmpty()) {
                return Optional.empty();
            }
            candidate = retry.get().toInstant();
        }
        return candidate.isAfter(after) ? Optional.of(candidate) : Optional.empty();
    }

    private static Cron parseCron(String prepared, String raw) {
        try {
            Cron cron = PARSER.parse(prepared);
            cron.validate();
            return cron;
        } catch (IllegalArgumentException exception) {
            throw new CronExpressionException("invalid cron expression: '" + raw + "'", exception);
        }
    }

    private static List<String> buildExecutionExpressions(String[] fields, String raw) {
        String[] preparedBase = fields.clone();
        for (int i = 0; i < fields.length; i++) {
            if (i == DAY_INDEX || i == DOW_INDEX) {
                continue;
            }
            preparedBase[i] = prepareField(fields[i], i, raw);
        }
        boolean isDowWildcard = isWildcardToken(fields[DOW_INDEX]);
        String preparedDow = isDowWildcard ? "*" : prepareDow(fields[DOW_INDEX], raw);
        List<String> dayVariants = prepareDayVariants(fields[DAY_INDEX], raw);
        boolean isDayWildcard = isWildcardToken(fields[DAY_INDEX]);
        List<String> expressions = new ArrayList<>();
        for (String dayVariant : dayVariants) {
            String preparedDay = isDayWildcard ? "*" : dayVariant;
            if (!isDayWildcard && !isDowWildcard) {
                expressions.add(joinWith(fields, preparedBase, preparedDay, "*"));
                expressions.add(joinWith(fields, preparedBase, "*", preparedDow));
            } else {
                expressions.add(joinWith(fields, preparedBase, preparedDay, preparedDow));
            }
        }
        return expressions;
    }

    private static String joinWith(String[] original, String[] preparedBase, String dayField, String dowField) {
        String[] copy = preparedBase.clone();
        copy[DAY_INDEX] = dayField;
        copy[DOW_INDEX] = dowField;
        List<String> out = new ArrayList<>(FIELD_COUNT);
        for (int i = 0; i < copy.length; i++) {
            out.add(copy[i] == null ? original[i] : copy[i]);
        }
        return String.join(" ", out);
    }

    private static boolean isWildcardToken(String field) {
        String token = field == null ? "" : field.trim();
        return "*".equals(token) || "?".equals(token);
    }

    private static List<String> prepareDayVariants(String field, String raw) {
        String token = field == null ? "" : field.trim();
        if ("?".equals(token)) {
            return List.of("*");
        }
        if (token.indexOf('?') >= 0) {
            throw invalid(raw);
        }
        String upper = token.toUpperCase(Locale.ROOT);
        if (upper.indexOf('W') >= 0) {
            return List.of(prepareNearestWeekday(upper, raw));
        }
        String[] items = upper.split(",", -1);
        Set<String> nonLast = new LinkedHashSet<>();
        boolean hasLast = false;
        for (String item : items) {
            if (item.isEmpty()) {
                throw invalid(raw);
            }
            if ("L".equals(item)) {
                hasLast = true;
                continue;
            }
            if (item.indexOf('L') >= 0) {
                throw invalid(raw);
            }
            String expanded = prepareRangeToken(item, DAY_INDEX, raw);
            for (String value : expanded.split(",")) {
                if (!value.isEmpty()) {
                    nonLast.add(value);
                }
            }
        }
        if (!hasLast) {
            if (nonLast.isEmpty()) {
                throw invalid(raw);
            }
            return List.of(String.join(",", nonLast));
        }
        if (nonLast.isEmpty()) {
            return List.of("L");
        }
        // cron-utils accepts L alone or a numeric list, but not L mixed in one
        // day list; split into alternatives and take the earliest match.
        List<String> variants = new ArrayList<>();
        variants.add(String.join(",", nonLast));
        variants.add("L");
        return variants;
    }

    private static String prepareNearestWeekday(String upper, String raw) {
        Matcher matcher = DAY_NEAREST_WEEKDAY.matcher(upper);
        if (!matcher.matches()) {
            throw invalid(raw);
        }
        String number = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        int day = parseBoundedInt(number, DAY_MIN, DAY_MAX, raw);
        return day + "W";
    }

    private static String prepareDow(String field, String raw) {
        String token = field == null ? "" : field.trim();
        if ("?".equals(token)) {
            return "*";
        }
        if (token.indexOf('?') >= 0) {
            throw invalid(raw);
        }
        String upper = token.toUpperCase(Locale.ROOT);
        String[] items = upper.split(",", -1);
        Set<String> values = new LinkedHashSet<>();
        boolean hasNthSpecial = false;
        boolean hasPlain = false;
        for (String item : items) {
            if (item.isEmpty()) {
                throw invalid(raw);
            }
            Matcher lastMatcher = DOW_LAST.matcher(item);
            if (lastMatcher.matches()) {
                String dow = lastMatcher.group(1);
                values.add(dow + "L");
                hasNthSpecial = true;
                continue;
            }
            Matcher nthMatcher = DOW_NTH.matcher(item);
            if (nthMatcher.matches()) {
                int dow = parseDowValue(nthMatcher.group(1), raw);
                values.add(dow + "#" + nthMatcher.group(2));
                hasNthSpecial = true;
                continue;
            }
            if (item.indexOf('#') >= 0 || item.indexOf('L') >= 0 || DOW_LAST_NUMERIC.matcher(item).matches()) {
                throw invalid(raw);
            }
            hasPlain = true;
            String expanded = prepareRangeToken(item, DOW_INDEX, raw);
            for (String value : expanded.split(",")) {
                if (!value.isEmpty()) {
                    values.add(value);
                }
            }
        }
        if (hasNthSpecial && hasPlain) {
            throw invalid(raw);
        }
        if (values.isEmpty()) {
            throw invalid(raw);
        }
        return String.join(",", values);
    }

    private static String prepareField(String field, int index, String raw) {
        String token = field == null ? "" : field.trim();
        if (token.isEmpty()) {
            throw invalid(raw);
        }
        if ("?".equals(token)) {
            if (index != DAY_INDEX && index != DOW_INDEX) {
                throw invalid(raw);
            }
            return "*";
        }
        if (token.indexOf('?') >= 0) {
            throw invalid(raw);
        }
        String upper = token.toUpperCase(Locale.ROOT);
        List<String> items = new ArrayList<>();
        for (String item : upper.split(",", -1)) {
            if (item.isEmpty()) {
                throw invalid(raw);
            }
            String expanded = prepareRangeToken(item, index, raw);
            items.add(expanded);
        }
        return String.join(",", items);
    }

    private static String prepareRangeToken(String token, int index, String raw) {
        String base = token;
        String step = null;
        int slash = token.indexOf('/');
        if (slash >= 0) {
            if (slash == 0 || slash == token.length() - 1 || token.indexOf('/', slash + 1) >= 0) {
                throw invalid(raw);
            }
            base = token.substring(0, slash);
            step = token.substring(slash + 1);
            parsePositiveStep(step, raw);
        }
        if ("*".equals(base)) {
            return prepareWildcardStep(step, index);
        }
        int dash = base.indexOf('-');
        if (dash >= 0) {
            return prepareRange(base, dash, index, step, raw);
        }
        int value = parseFieldValue(base, index, raw);
        Bounds bounds = boundsFor(index);
        validateBounds(value, bounds, raw);
        if (step != null) {
            return value + "-" + bounds.max + "/" + step;
        }
        return String.valueOf(value);
    }

    private static String prepareWildcardStep(String step, int index) {
        if (step == null) {
            return "*";
        }
        Bounds wildcardBounds = boundsFor(index);
        int stepValue = Integer.parseInt(step);
        if (stepValue > wildcardBounds.max - wildcardBounds.min) {
            // croniter expands an over-range step over the full wildcard to its first value only.
            return String.valueOf(wildcardBounds.min);
        }
        return "*" + "/" + step;
    }

    private static String prepareRange(String base, int dash, int index, String step, String raw) {
        if (dash == 0 || dash == base.length() - 1) {
            throw invalid(raw);
        }
        String startText = base.substring(0, dash);
        String endText = base.substring(dash + 1);
        int start = parseFieldValue(startText, index, raw);
        int end = parseFieldValue(endText, index, raw);
        Bounds bounds = boundsFor(index);
        validateBounds(start, bounds, raw);
        validateBounds(end, bounds, raw);
        if (start > end) {
            return expandWrappedRange(start, end, step, bounds);
        }
        if (start == end) {
            return expandWrappedRange(start, end, step, bounds);
        }
        String preparedStart = String.valueOf(start);
        String preparedEnd = String.valueOf(end);
        return step == null ? preparedStart + "-" + preparedEnd
                : preparedStart + "-" + preparedEnd + "/" + step;
    }

    private static String expandWrappedRange(int start, int end, String stepText, Bounds bounds) {
        int step = stepText == null ? 1 : Integer.parseInt(stepText);
        if (start == end) {
            Set<Integer> all = new LinkedHashSet<>();
            for (int value = bounds.min; value <= bounds.max; value += step) {
                all.add(value);
            }
            return joinInts(all);
        }
        List<Integer> first = new ArrayList<>();
        for (int value = start; value <= bounds.max; value += step) {
            first.add(value);
        }
        int toSkip = 0;
        if (!first.isEmpty()) {
            int last = first.get(first.size() - 1);
            int wholeSize = bounds.max - bounds.min + 1;
            int alreadySkipped = wholeSize - 1 - (last - bounds.min);
            int curPos = last - bounds.min;
            if ((curPos + step) > wholeSize && alreadySkipped < step) {
                toSkip = step - alreadySkipped;
            }
        }
        Set<Integer> values = new LinkedHashSet<>();
        values.addAll(first);
        for (int value = bounds.min + toSkip; value <= end; value += step) {
            values.add(value);
        }
        return joinInts(values);
    }

    private static String joinInts(Set<Integer> values) {
        List<String> parts = new ArrayList<>(values.size());
        for (Integer value : values) {
            parts.add(String.valueOf(value));
        }
        return String.join(",", parts);
    }

    private static void parsePositiveStep(String step, String raw) {
        try {
            int value = Integer.parseInt(step);
            if (value <= 0) {
                throw invalid(raw);
            }
        } catch (NumberFormatException exception) {
            throw invalid(raw);
        }
    }

    private static int parseFieldValue(String value, int index, String raw) {
        if (index == MONTH_INDEX && MONTH_ALPHAS.containsKey(value)) {
            return MONTH_ALPHAS.get(value);
        }
        if (index == DOW_INDEX) {
            if (DOW_ALPHAS.containsKey(value)) {
                return DOW_ALPHAS.get(value);
            }
        }
        return parseBoundedInt(value, boundsFor(index).min, boundsFor(index).max, raw);
    }

    private static int parseDowValue(String value, String raw) {
        if (DOW_ALPHAS.containsKey(value)) {
            return DOW_ALPHAS.get(value);
        }
        return parseBoundedInt(value, DOW_MIN, DOW_MAX, raw);
    }

    private static int parseBoundedInt(String value, int min, int max, String raw) {
        if (value == null || !value.matches("\\d+")) {
            throw invalid(raw);
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < min || parsed > max) {
                throw invalid(raw);
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw invalid(raw);
        }
    }

    private static void validateBounds(int value, Bounds bounds, String raw) {
        if (value < bounds.min || value > bounds.max) {
            throw invalid(raw);
        }
    }

    private static Bounds boundsFor(int index) {
        return switch (index) {
            case SECOND_INDEX, MINUTE_INDEX -> new Bounds(MINUTE_MIN, MINUTE_MAX);
            case HOUR_INDEX -> new Bounds(HOUR_MIN, HOUR_MAX);
            case DAY_INDEX -> new Bounds(DAY_MIN, DAY_MAX);
            case MONTH_INDEX -> new Bounds(MONTH_MIN, MONTH_MAX);
            case DOW_INDEX -> new Bounds(DOW_MIN, DOW_MAX);
            case YEAR_INDEX -> new Bounds(YEAR_MIN, YEAR_MAX);
            default -> throw new IllegalArgumentException("unsupported cron field index: " + index);
        };
    }

    private static CronExpressionException invalid(String raw) {
        return new CronExpressionException("invalid cron expression: '" + raw + "'");
    }

    private record Bounds(int min, int max) {
    }
}
