/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * Policy repository of the personal edition, which has no {@code cron_policy}
 * table. The value lives in memory and starts from the Python default.
 *
 * @since 0.1.6
 */
public class InMemoryCronPolicyRepository implements CronPolicyRepository {
    private final Clock clock;
    private CronPolicy policy;

    /**
     * Creates the repository on the system clock.
     */
    public InMemoryCronPolicyRepository() {
        this(Clock.systemUTC());
    }

    /**
     * Creates the repository.
     *
     * @param clock clock used for timestamps
     */
    public InMemoryCronPolicyRepository(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Optional<CronPolicy> find() {
        return Optional.ofNullable(policy);
    }

    @Override
    public CronPolicy insert(int maxJobsPerUser) {
        Instant now = clock.instant();
        policy = new CronPolicy(1, maxJobsPerUser, now, now);
        return policy;
    }

    @Override
    public CronPolicy update(int id, int maxJobsPerUser) {
        if (policy == null) {
            return insert(maxJobsPerUser);
        }
        policy = new CronPolicy(policy.id(), maxJobsPerUser, policy.createdAt(), clock.instant());
        return policy;
    }

    @Override
    public void delete() {
        policy = null;
    }
}
