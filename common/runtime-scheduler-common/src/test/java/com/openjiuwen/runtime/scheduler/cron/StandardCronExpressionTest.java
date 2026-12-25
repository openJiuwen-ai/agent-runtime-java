/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.scheduler.cron;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link StandardCronExpression} golden vectors matching Python
 * croniter (5-field and 7-field expressions, second_at_beginning=True).
 *
 * @since 0.1.5
 */
class StandardCronExpressionTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final Instant SHANGHAI_BASE =
            LocalDateTime.of(2026, 12, 22, 10, 0, 0).atZone(SHANGHAI).toInstant();

    @Test
    void parse_fiveFieldExpressions_normalizesToSevenFieldsAndReturnsNextFireTimes() {
        StandardCronExpression dailyExpr = StandardCronExpression.parse("0 9 * * *");
        assertThat(dailyExpr.normalized()).isEqualTo("0 0 9 * * * *");
        assertThat(dailyExpr.nextFireTime(Instant.parse("2026-01-01T00:00:00Z"), SHANGHAI).orElseThrow())
                .isEqualTo(Instant.parse("2026-01-01T01:00:00Z"));

        List<Instant> weekdays = StandardCronExpression.parse("30 8 * * 1-5")
                .nextFireTimes(Instant.parse("2026-01-02T00:00:00Z"), SHANGHAI, 3);
        assertThat(weekdays).containsExactly(
                Instant.parse("2026-01-02T00:30:00Z"),
                Instant.parse("2026-01-05T00:30:00Z"),
                Instant.parse("2026-01-06T00:30:00Z"));

        List<Instant> every15 = StandardCronExpression.parse("*/15 * * * *")
                .nextFireTimes(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC, 3);
        assertThat(every15).containsExactly(
                Instant.parse("2026-01-01T00:15:00Z"),
                Instant.parse("2026-01-01T00:30:00Z"),
                Instant.parse("2026-01-01T00:45:00Z"));
    }

    @Test
    void nextFireTime_sevenFieldPageExpressions_matchCroniterGoldenVectors() {
        assertNext("0 0 8 * * ? *", LocalDateTime.of(2026, 12, 23, 8, 0));
        assertNext("0 */15 * * * ? *", LocalDateTime.of(2026, 12, 22, 10, 15));
        assertNext("0 0 8 ? * MON *", LocalDateTime.of(2026, 12, 28, 8, 0));
        assertNext("0 0 8 15 * ? *", LocalDateTime.of(2027, 1, 15, 8, 0));
        assertNext("0 0 8 * * ? 2027", LocalDateTime.of(2027, 1, 1, 8, 0));
        assertNext("*/15 * * * * * *", LocalDateTime.of(2026, 12, 22, 10, 0, 15));
        assertNext("0 0/30 9-18 * * ? *", LocalDateTime.of(2026, 12, 22, 10, 30));
        assertNext("0 0 8 ? * ? *", LocalDateTime.of(2026, 12, 23, 8, 0));
        assertNext("0 0 8 ? * sun *", LocalDateTime.of(2026, 12, 27, 8, 0));
        assertNext("0 0 8 * jan ? *", LocalDateTime.of(2027, 1, 1, 8, 0));
        assertNext("0 0 8 * nov-feb ? *", LocalDateTime.of(2026, 12, 23, 8, 0));
        assertNext("0 0 8 * * fri-mon *", LocalDateTime.of(2026, 12, 25, 8, 0));
        assertNext("0 0 8 * * 0-6 *", LocalDateTime.of(2026, 12, 23, 8, 0));
    }

    @Test
    void nextFireTime_sevenFieldSpecialSyntax_matchesCroniter() {
        assertNext("0 0 8 L * ? *", LocalDateTime.of(2026, 12, 31, 8, 0));
        assertNext("0 0 8 1,L * ? *", LocalDateTime.of(2026, 12, 31, 8, 0));
        assertNext("0 0 8 ? * L0,L1 *", LocalDateTime.of(2026, 12, 27, 8, 0));
        assertNext("0 0 8 * * 1#2 *", LocalDateTime.of(2027, 1, 11, 8, 0));
        assertNext("0 0 8 ? * MON#2 *", LocalDateTime.of(2027, 1, 11, 8, 0));
        assertNext("0 0 8 ? * 0#2,1#3 *", LocalDateTime.of(2027, 1, 10, 8, 0));
        assertNext("0 0 8 1W 8 ? *", LocalDateTime.of(2027, 8, 2, 8, 0));
        assertNext("0 0 8 31W 2 ? *", LocalDateTime.of(2027, 2, 26, 8, 0));
        assertNext("0 0 8 15W 8 ? *", LocalDateTime.of(2027, 8, 16, 8, 0));
    }

    @Test
    void nextFireTime_domAndDowRestricted_usesCroniterOrSemantics() {
        assertNext("0 0 8 1 * 1 *", LocalDateTime.of(2026, 12, 28, 8, 0));
        assertNext("0 0 8 1,15 * 1 *", LocalDateTime.of(2026, 12, 28, 8, 0));
        assertNext("0 0 8 * * * *", LocalDateTime.of(2026, 12, 23, 8, 0));
    }

    @Test
    void nextFireTime_dayOfWeekZeroIsSundayAndSevenIsRejectedInSevenField() {
        assertNext("0 0 9 ? * 0 *", LocalDateTime.of(2026, 12, 27, 9, 0));
        assertNext("0 0 9 ? * 1 *", LocalDateTime.of(2026, 12, 28, 9, 0));
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 * * 7 *"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse("0 9 * * 7"))
                .isInstanceOf(CronExpressionException.class);
    }

    @Test
    void nextFireTime_acrossDst_keepsWallClockTime() {
        Optional<Instant> next = StandardCronExpression.parse("0 0 9 * * ? *")
                .nextFireTime(Instant.parse("2026-03-07T15:00:00Z"), NEW_YORK);
        assertThat(next).contains(Instant.parse("2026-03-08T13:00:00Z"));
    }

    @Test
    void parse_invalidSyntaxAndWrongArity_rejected() {
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 * * ?"))
                .isInstanceOf(CronExpressionException.class)
                .hasMessageContaining("5 or 7 fields");
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 * * 1#0 *"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 LW * ? *"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 * * 1L *"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 * * 1#2,MON *"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse("61 0 9 * * ? *"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse("0 0 9 ? * * * ?"))
                .isInstanceOf(CronExpressionException.class);
        assertThatThrownBy(() -> StandardCronExpression.parse(""))
                .isInstanceOf(CronExpressionException.class);
    }

    @Test
    void nextFireTime_impossibleDate_hasNoNextOrFailsValidation() {
        Optional<Instant> next;
        try {
            next = StandardCronExpression.parse("0 0 30 2 *")
                    .nextFireTime(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        } catch (CronExpressionException expected) {
            return;
        }
        assertThat(next).isEmpty();
    }

    private static void assertNext(String expression, LocalDateTime expectedLocal) {
        Optional<Instant> next = StandardCronExpression.parse(expression)
                .nextFireTime(SHANGHAI_BASE, SHANGHAI);
        assertThat(next).as(expression).contains(expectedLocal.atZone(SHANGHAI).toInstant());
    }
}
