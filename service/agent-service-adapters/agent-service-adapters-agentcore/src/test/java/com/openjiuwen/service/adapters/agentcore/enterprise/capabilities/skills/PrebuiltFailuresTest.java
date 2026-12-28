/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Verifies the memory of failed rows.
 *
 * @since 2026-12-28
 */
class PrebuiltFailuresTest {
    private static final Path TENANT = Path.of("tenant");
    private static final PrebuiltSkillInstaller.Result FAILED = new PrebuiltSkillInstaller.Result("id", "", false, "x");

    private Instant now = Instant.EPOCH;
    private final PrebuiltFailures<String> failures = new PrebuiltFailures<>(new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    });

    @Test
    void recall_failedRow_endsWithThePauseAndIsNotSharedByTenants() {
        failures.remember(TENANT, "row", FAILED);
        assertThat(failures.recall(TENANT, "row")).contains(FAILED);
        assertThat(failures.recall(Path.of("other"), "row")).isEmpty();
        assertThat(failures.recall(TENANT, "changed row")).isEmpty();
        now = now.plus(PrebuiltFailures.PAUSE);
        assertThat(failures.recall(TENANT, "row")).isEmpty();
    }

    @Test
    void remember_tooManyRows_forgetsTheOldest() {
        for (int index = 0; index <= PrebuiltFailures.MAX_ROWS; index++) {
            failures.remember(TENANT, "row " + index, FAILED);
        }
        assertThat(failures.recall(TENANT, "row 0")).isEmpty();
        assertThat(failures.recall(TENANT, "row 1")).isPresent();
    }
}
