/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The rows that failed lately. The rows are synchronised at every agent build, which can be every message, so a source
 * that does not answer would otherwise delay each of them by its timeout. Rows are compared with {@code equals}, so a
 * changed row is not the one that failed.
 *
 * @since 2026-12-28
 */
final class PrebuiltFailures {
    /** Time a failed row is left alone. */
    static final Duration PAUSE = Duration.ofMinutes(5);

    /** Most rows remembered; beyond that the oldest is forgotten and tried again. */
    static final int MAX_ROWS = 1000;

    private final Clock clock;
    private final Map<Key, Failure> failures = new LinkedHashMap<>();

    /**
     * Creates an empty memory.
     *
     * @param clock tells the time
     */
    PrebuiltFailures(Clock clock) {
        this.clock = clock;
    }

    /**
     * Returns the failure of a row whose pause is not over.
     *
     * @param skillsDirectory skills directory of the tenant
     * @param row the row
     * @return its last result
     */
    synchronized Optional<PrebuiltSkillInstaller.Result> recall(Path skillsDirectory, Object row) {
        failures.values().removeIf(failure -> !clock.instant().isBefore(failure.end()));
        return Optional.ofNullable(failures.get(new Key(skillsDirectory, row))).map(Failure::result);
    }

    /**
     * Remembers a failure.
     *
     * @param skillsDirectory skills directory of the tenant
     * @param row the row
     * @param result its result
     */
    synchronized void remember(Path skillsDirectory, Object row, PrebuiltSkillInstaller.Result result) {
        failures.put(new Key(skillsDirectory, row), new Failure(result, clock.instant().plus(PAUSE)));
        if (failures.size() > MAX_ROWS) {
            failures.remove(failures.keySet().iterator().next());
        }
    }

    private record Key(Path skillsDirectory, Object row) {
    }

    private record Failure(PrebuiltSkillInstaller.Result result, Instant end) {
    }
}
