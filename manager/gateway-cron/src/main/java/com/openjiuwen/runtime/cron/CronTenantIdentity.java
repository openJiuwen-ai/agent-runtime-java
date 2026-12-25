/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Tenant identity triple used by {@code cron.job.*}: mandatory in the
 * enterprise edition, possibly blank in the personal edition.
 *
 * @param groupId group id
 * @param botId bot id
 * @param userId user id
 * @since 0.1.5
 */
public record CronTenantIdentity(String groupId, String botId, String userId) {
    private static final String MISSING_IDENTITY_MESSAGE =
            "enterprise cron requires group_id, bot_id and user_id";

    /**
     * Trims identity values and validates that all three are present.
     *
     * @param groupId raw group id
     * @param botId raw bot id
     * @param userId raw user id
     * @return validated identity
     * @throws CronApiException with BAD_REQUEST when one value is blank
     */
    public static CronTenantIdentity require(String groupId, String botId, String userId) {
        String normalizedGroup = normalize(groupId);
        String normalizedBot = normalize(botId);
        String normalizedUser = normalize(userId);
        if (normalizedGroup.isEmpty() || normalizedBot.isEmpty() || normalizedUser.isEmpty()) {
            throw CronApiException.badRequest(MISSING_IDENTITY_MESSAGE);
        }
        return new CronTenantIdentity(normalizedGroup, normalizedBot, normalizedUser);
    }

    /**
     * Builds the identity of the personal edition. The three values may be
     * blank, as they are for the jobs written before tenant ids existed; they
     * are compared as written, so a blank owner only matches a blank owner.
     *
     * @param groupId raw group id
     * @param botId raw bot id
     * @param userId raw user id
     * @return normalized identity, never null
     */
    public static CronTenantIdentity personal(String groupId, String botId, String userId) {
        return new CronTenantIdentity(normalize(groupId), normalize(botId), normalize(userId));
    }

    /**
     * Returns whether the job belongs to this tenant.
     *
     * @param job cron job
     * @return true when group, bot and owner match
     */
    public boolean owns(CronJob job) {
        return groupId.equals(job.getGroupId())
                && botId.equals(job.getBotId())
                && userId.equals(job.getUserId());
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
