/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.iam;

import static com.openjiuwen.manager.identity.core.iam.Services.CAP;
import static com.openjiuwen.manager.identity.core.iam.Services.FEDERATION_CONNECTION;
import static com.openjiuwen.manager.identity.core.iam.Services.IDENTITY_ORG;
import static com.openjiuwen.manager.identity.core.iam.Services.IDENTITY_USER;
import static com.openjiuwen.manager.identity.core.iam.Services.MEMBERSHIP;
import static com.openjiuwen.manager.identity.core.iam.Services.ORG_SORT_FIELDS;
import static com.openjiuwen.manager.identity.core.iam.Services.filter;
import static com.openjiuwen.manager.identity.core.iam.Services.g;

import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/core/iam/services.py ({@code OrgService}).
 *
 * <p>Organization directory management: CRUD of {@code identity_org} plus membership operations. Validation
 * failures (Python {@code ValueError}) are raised as {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
@Service
public class OrgService {
    private static final Logger LOG = LoggerFactory.getLogger(OrgService.class);

    private final DbHandler handler;

    private final Clock clock;

    /**
     * Creates the service bean.
     *
     * @param handler identity database handler
     * @param clockProvider optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public OrgService(DbHandler handler, ObjectProvider<Clock> clockProvider) {
        this(handler, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler identity database handler
     * @param clock clock used for {@code created_at} / {@code updated_at}
     */
    public OrgService(DbHandler handler, Clock clock) {
        this.handler = handler;
        this.clock = clock;
    }

    /**
     * Lists orgs with paging, optional status filter, search and sorting.
     *
     * @param page 1-based page number
     * @param pageSize page size (clamped to 1..200)
     * @param search case-insensitive search on group_id / display_name, or null
     * @param status status filter, or null
     * @param sortBy sort field, or null
     * @param sortOrder {@code asc}/{@code desc}, or null
     * @return {@code {"items", "total", "page", "page_size"}}
     */
    public Map<String, Object> list(int page, int pageSize, String search, String status, String sortBy,
            String sortOrder) {
        Map<String, Object> filters = new LinkedHashMap<>();
        String statusQ = Utils.stripOptional(status);
        if (statusQ != null) {
            filters.put("status", statusQ);
        }
        List<Map.Entry<String, Boolean>> orderBy = Services.resolveOrderBy(sortBy, sortOrder, ORG_SORT_FIELDS,
                List.of(Map.entry("created_at", false)));
        String searchQ = (search == null ? "" : search).strip();
        if (!searchQ.isEmpty()) {
            int clampedPage = Math.max(page, 1);
            int clampedSize = Math.min(Math.max(pageSize, 1), 200);
            List<Map<String, Object>> rows = handler.listRecords(IDENTITY_ORG, filters, CAP, 0, orderBy);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (Services.orgMatchesSearch(r, searchQ)) {
                    items.add(Services.orgOut(r));
                }
            }
            return Services.slicePage(items, clampedPage, clampedSize);
        }
        return Services.paginate(handler, IDENTITY_ORG, filters, Services::orgOut,
                new Services.PageOpts(page, pageSize, orderBy));
    }

    /**
     * Lists orgs with default options.
     *
     * @param page page number
     * @param pageSize page size
     * @return page body
     */
    public Map<String, Object> list(int page, int pageSize) {
        return list(page, pageSize, null, null, null, null);
    }

    /**
     * Reads one org.
     *
     * @param groupId group id
     * @return the org projection, or empty when missing
     */
    public Optional<Map<String, Object>> get(String groupId) {
        return handler.get(IDENTITY_ORG, filter("group_id", groupId)).map(Services::orgOut);
    }

    /**
     * Creates an org; a missing group_id gets a random UUID.
     *
     * @param groupId requested group id, or null
     * @param displayName display name
     * @return the created org
     * @throws IllegalArgumentException on invalid id or when the org already exists
     */
    public Map<String, Object> create(String groupId, String displayName) {
        String raw = Utils.stripOptional(groupId);
        String gid = Utils.validateIdentityId(raw != null ? raw : Utils.newUuid4(), "group_id");
        if (handler.get(IDENTITY_ORG, filter("group_id", gid)).isPresent()) {
            throw new IllegalArgumentException("org already exists: " + gid);
        }
        Object now = Utils.utcNow(clock);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("group_id", gid);
        data.put("display_name", displayName.strip());
        data.put("status", "active");
        data.put("created_at", now);
        data.put("updated_at", now);
        handler.create(IDENTITY_ORG, data);
        LOG.info("[IAM] org.create group_id={} display_name={}", gid, displayName.strip());
        return Services.orgOut(handler.get(IDENTITY_ORG, filter("group_id", gid)).orElse(null));
    }

    /**
     * Updates an org's display name and/or status.
     *
     * @param groupId group id
     * @param displayName new display name, or null to keep
     * @param status new status, or null to keep
     * @return the updated org, or empty when missing
     */
    public Optional<Map<String, Object>> update(String groupId, String displayName, String status) {
        if (handler.get(IDENTITY_ORG, filter("group_id", groupId)).isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("updated_at", Utils.utcNow(clock));
        if (displayName != null) {
            updates.put("display_name", displayName.strip());
        }
        if (status != null) {
            updates.put("status", status.strip());
        }
        handler.update(IDENTITY_ORG, filter("group_id", groupId), updates);
        return handler.get(IDENTITY_ORG, filter("group_id", groupId)).map(Services::orgOut);
    }

    /**
     * Deletes an org and its memberships.
     *
     * @param groupId group id
     * @return false when the org does not exist
     * @throws IllegalArgumentException for the reserved no-org group or an org bound to a federation connection
     */
    public boolean delete(String groupId) {
        if (IdentityModels.NO_ORG_GROUP_ID.equals(groupId)) {
            throw new IllegalArgumentException("cannot delete the reserved '无组织' org");
        }
        if (handler.get(IDENTITY_ORG, filter("group_id", groupId)).isEmpty()) {
            return false;
        }
        List<Map<String, Object>> boundConnections =
                handler.listRecords(FEDERATION_CONNECTION, filter("group_id", groupId), 1, 0);
        if (!boundConnections.isEmpty()) {
            throw new IllegalArgumentException("cannot delete an org bound to a federation connection");
        }
        Services.deleteWhere(handler, MEMBERSHIP, filter("group_id", groupId), "id");
        // Bot visibility (org scope) lives in the management database; claw_manager cleans it up itself
        // (cross-database, not handled here).
        handler.delete(IDENTITY_ORG, filter("group_id", groupId));
        LOG.info("[IAM] org.delete group_id={}", groupId);
        return true;
    }

    /**
     * Lists the users of an org; {@code __none__} means users without any org binding.
     *
     * @param groupId group id
     * @return user projections
     */
    public List<Map<String, Object>> listMembers(String groupId) {
        if (IdentityModels.NO_ORG_GROUP_ID.equals(groupId)) {
            List<Map<String, Object>> users = handler.listRecords(IDENTITY_USER, new LinkedHashMap<>(), CAP, 0);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> u : users) {
                List<Map<String, Object>> mem =
                        handler.listRecords(MEMBERSHIP, filter("user_id", g(u, "user_id")), 1, 0);
                if (mem.isEmpty()) {
                    out.add(Services.userOut(u));
                }
            }
            return out;
        }
        List<Map<String, Object>> rows = handler.listRecords(MEMBERSHIP, filter("group_id", groupId), CAP, 0);
        List<Map<String, Object>> members = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            handler.get(IDENTITY_USER, filter("user_id", g(r, "user_id")))
                    .ifPresent(u -> members.add(Services.userOut(u)));
        }
        return members;
    }

    /**
     * Adds users to an org (idempotent: existing memberships are skipped).
     *
     * @param groupId group id
     * @param userIds user ids (blank entries are ignored)
     * @return the user ids that were actually added
     * @throws IllegalArgumentException for the no-org group, a missing org or a missing user
     */
    public List<String> addMembers(String groupId, List<String> userIds) {
        if (IdentityModels.NO_ORG_GROUP_ID.equals(groupId)) {
            throw new IllegalArgumentException("cannot add members to the no-org group");
        }
        if (handler.get(IDENTITY_ORG, filter("group_id", groupId)).isEmpty()) {
            throw new IllegalArgumentException("org not found: " + groupId);
        }
        List<String> added = new ArrayList<>();
        Object now = Utils.utcNow(clock);
        for (String raw : userIds) {
            String uid = Utils.stripOptional(raw);
            if (uid == null) {
                continue;
            }
            if (handler.get(IDENTITY_USER, filter("user_id", uid)).isEmpty()) {
                throw new IllegalArgumentException("user not found: " + uid);
            }
            List<Map<String, Object>> exists =
                    handler.listRecords(MEMBERSHIP, filter("user_id", uid, "group_id", groupId), 1, 0);
            if (!exists.isEmpty()) {
                continue;
            }
            Map<String, Object> data = filter("user_id", uid, "group_id", groupId);
            data.put("created_at", now);
            data.put("updated_at", now);
            handler.create(MEMBERSHIP, data);
            added.add(uid);
        }
        LOG.info("[IAM] org.add_members group_id={} added={}", groupId, added);
        return added;
    }

    /**
     * Removes a user from an org.
     *
     * @param groupId group id
     * @param userId user id
     * @return always true
     * @throws IllegalArgumentException for the no-org group
     */
    public boolean removeMember(String groupId, String userId) {
        if (IdentityModels.NO_ORG_GROUP_ID.equals(groupId)) {
            throw new IllegalArgumentException("cannot remove members from the no-org group");
        }
        Services.deleteWhere(handler, MEMBERSHIP, filter("user_id", userId, "group_id", groupId), "id");
        LOG.info("[IAM] org.remove_member group_id={} user_id={}", groupId, userId);
        return true;
    }
}
