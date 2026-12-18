/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

/**
 * Identity whose teams Manager must reclaim after a successful identity change relayed through
 * {@code /idp} (the choice between {@code _reclaim_org_teams} and {@code _reclaim_user_teams} in
 * manager_server/manager_web.py).
 *
 * @param kind whether an organisation or a user is affected
 * @param id decoded organisation (group) id or user id
 * @since 2026-12-18
 */
public record ReclaimTarget(Kind kind, String id) {
    /**
     * Affected identity type.
     */
    public enum Kind {
        /** An organisation was deleted: {@code POST /api/v1/orgs/{id}/reclaim-teams}. */
        ORG,
        /** A user was deleted or lost an organisation: {@code POST /api/v1/users/{id}/reclaim-teams}. */
        USER
    }

    /**
     * Organisation target.
     *
     * @param groupId decoded organisation id
     * @return the target
     */
    public static ReclaimTarget org(String groupId) {
        return new ReclaimTarget(Kind.ORG, groupId);
    }

    /**
     * User target.
     *
     * @param userId decoded user id
     * @return the target
     */
    public static ReclaimTarget user(String userId) {
        return new ReclaimTarget(Kind.USER, userId);
    }
}
