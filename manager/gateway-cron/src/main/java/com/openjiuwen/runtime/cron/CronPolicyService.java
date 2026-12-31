/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Per-user active cron job limit service backed by {@code cron_policy}.
 *
 * @since 0.1.5
 */
public class CronPolicyService {
    private final CronPolicyRepository repository;
    private final Clock clock;

    /**
     * Creates the policy service.
     *
     * @param repository policy repository
     * @param clock clock used for timestamps
     */
    public CronPolicyService(CronPolicyRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Returns the current limit, or the Python default of 5 when no row exists.
     *
     * @return max active jobs per user
     */
    public int currentMaxJobsPerUser() {
        return repository.find().map(CronPolicy::maxJobsPerUser)
                .orElse(CronPolicy.DEFAULT_MAX_JOBS_PER_USER);
    }

    /**
     * Upserts the policy row.
     *
     * @param rawLimit raw request value
     * @return stored policy view
     */
    public Map<String, Object> upsert(Object rawLimit) {
        int limit = requireLimit(rawLimit);
        CronPolicy saved = repository.find()
                .map(existing -> repository.update(existing.id(), limit))
                .orElseGet(() -> repository.insert(limit));
        return toMap(saved);
    }

    /**
     * Deletes the policy row.
     */
    public void delete() {
        repository.delete();
    }

    /**
     * Enforces the active-job limit when enabling or creating a job.
     *
     * @param activeCount current active job count for the owner
     * @param isEnabling whether this operation enables a job
     */
    public void validateActiveLimit(int activeCount, boolean isEnabling) {
        if (!isEnabling) {
            return;
        }
        int max = currentMaxJobsPerUser();
        if (max == 0) {
            throw CronApiException.badRequest("maximum active cron jobs per user is 0; enabling is disabled");
        }
        if (activeCount >= max) {
            throw CronApiException.badRequest(
                    "maximum active cron jobs per user exceeded: limit=" + max);
        }
    }

    private static int requireLimit(Object raw) {
        if (raw == null || raw instanceof Boolean) {
            throw CronApiException.badRequest("max_jobs_per_user must be an integer >= 0");
        }
        int value;
        if (raw instanceof Number number) {
            double numeric = number.doubleValue();
            if (numeric != Math.rint(numeric)) {
                throw CronApiException.badRequest("max_jobs_per_user must be an integer >= 0");
            }
            value = number.intValue();
        } else {
            try {
                value = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException exception) {
                throw CronApiException.badRequest("max_jobs_per_user must be an integer >= 0");
            }
        }
        if (value < 0) {
            throw CronApiException.badRequest("max_jobs_per_user must be an integer >= 0");
        }
        return value;
    }

    private static Map<String, Object> toMap(CronPolicy policy) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", policy.id());
        result.put("max_jobs_per_user", policy.maxJobsPerUser());
        result.put("created_at", formatInstant(policy.createdAt()));
        result.put("updated_at", formatInstant(policy.updatedAt()));
        return result;
    }

    private static Object formatInstant(Instant instant) {
        Object result = null;
        if (instant != null) {
            result = instant.toString();
        }
        return result;
    }
}
