/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.iam;

import static com.openjiuwen.manager.identity.core.iam.Services.AUTH_IDENTITY;
import static com.openjiuwen.manager.identity.core.iam.Services.AUTH_SESSION;
import static com.openjiuwen.manager.identity.core.iam.Services.CAP;
import static com.openjiuwen.manager.identity.core.iam.Services.FEDERATED_IDENTITY;
import static com.openjiuwen.manager.identity.core.iam.Services.FEDERATION_LOGIN_CODE;
import static com.openjiuwen.manager.identity.core.iam.Services.IDENTITY_ORG;
import static com.openjiuwen.manager.identity.core.iam.Services.IDENTITY_USER;
import static com.openjiuwen.manager.identity.core.iam.Services.LOCAL;
import static com.openjiuwen.manager.identity.core.iam.Services.MEMBERSHIP;
import static com.openjiuwen.manager.identity.core.iam.Services.USER_SORT_FIELDS;
import static com.openjiuwen.manager.identity.core.iam.Services.filter;
import static com.openjiuwen.manager.identity.core.iam.Services.g;

import com.openjiuwen.manager.identity.core.auth.Password;
import com.openjiuwen.manager.identity.infrastructure.Utils;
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
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of identity_center/core/iam/services.py ({@code UserService}).
 *
 * <p>User directory management: CRUD of {@code identity_user}, its local password identity and its org
 * memberships. Credentials and password hashes are never part of any projection. Validation failures (Python
 * {@code ValueError}) are raised as {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
@Service
public class UserService {
    private static final Logger LOG = LoggerFactory.getLogger(UserService.class);

    private final DbHandler handler;

    private final Clock clock;

    /**
     * Creates the service bean.
     *
     * @param handler identity database handler
     * @param clockProvider optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public UserService(DbHandler handler, ObjectProvider<Clock> clockProvider) {
        this(handler, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler identity database handler
     * @param clock clock used for {@code created_at} / {@code updated_at}
     */
    public UserService(DbHandler handler, Clock clock) {
        this.handler = handler;
        this.clock = clock;
    }

    /**
     * Filter options of the user list (groups the keyword-only Python parameters).
     *
     * @param search case-insensitive search on user_id / display_name, or null
     * @param status status filter, or null
     * @param isAdmin is_admin filter, or null
     * @param sortBy sort field, or null
     * @param sortOrder {@code asc}/{@code desc}, or null
     */
    public record ListOptions(String search, String status, Boolean isAdmin, String sortBy, String sortOrder) {
    }

    /**
     * Lists users with paging, filters, search and sorting.
     *
     * @param page 1-based page number
     * @param pageSize page size (clamped to 1..200)
     * @param options filter/sort options
     * @return {@code {"items", "total", "page", "page_size"}}
     */
    public Map<String, Object> list(int page, int pageSize, ListOptions options) {
        Map<String, Object> filters = new LinkedHashMap<>();
        String statusQ = Utils.stripOptional(options.status());
        if (statusQ != null) {
            filters.put("status", statusQ);
        }
        if (options.isAdmin() != null) {
            filters.put("is_admin", options.isAdmin());
        }
        List<Map.Entry<String, Boolean>> orderBy = Services.resolveOrderBy(options.sortBy(), options.sortOrder(),
                USER_SORT_FIELDS, List.of(Map.entry("created_at", false)));
        String searchQ = (options.search() == null ? "" : options.search()).strip();
        if (!searchQ.isEmpty()) {
            int clampedPage = Math.max(page, 1);
            int clampedSize = Math.min(Math.max(pageSize, 1), 200);
            List<Map<String, Object>> rows = handler.listRecords(IDENTITY_USER, filters, CAP, 0, orderBy);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (Services.userMatchesSearch(r, searchQ)) {
                    items.add(Services.userOut(r));
                }
            }
            return Services.slicePage(items, clampedPage, clampedSize);
        }
        return Services.paginate(handler, IDENTITY_USER, filters, Services::userOut,
                new Services.PageOpts(page, pageSize, orderBy));
    }

    /**
     * Lists users with default options.
     *
     * @param page page number
     * @param pageSize page size
     * @return page body
     */
    public Map<String, Object> list(int page, int pageSize) {
        return list(page, pageSize, new ListOptions(null, null, null, null, null));
    }

    /**
     * Reads one user with safe directory metadata: local username, identity provider and org ids.
     *
     * @param userId user id
     * @return the user projection, or empty when missing
     */
    public Optional<Map<String, Object>> get(String userId) {
        Optional<Map<String, Object>> row = handler.get(IDENTITY_USER, filter("user_id", userId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> out = Services.userOut(row.get());
        // Username is safe directory metadata needed by Manager configuration backup/restore. Credentials and
        // password hashes remain private and are never included in this projection.
        List<Map<String, Object>> localIdentities =
                handler.listRecords(AUTH_IDENTITY, filter("provider", LOCAL, "user_id", userId), 1, 0);
        out.put("username", localIdentities.isEmpty()
                ? null : Services.pyStr(g(localIdentities.get(0), "external_subject")));
        out.put("identity_provider", localIdentities.isEmpty() ? "federated" : LOCAL);
        out.put("group_ids", listOrgIds(userId));
        return Optional.of(out);
    }

    /**
     * Resolves safe user metadata by local login name, without credentials.
     *
     * @param username local login name
     * @return the user projection, or empty when no local identity has that name
     * @throws IllegalArgumentException when the username is invalid
     */
    public Optional<Map<String, Object>> getByLocalUsername(String username) {
        String normalized = Utils.validateIdentityId(username, "username");
        List<Map<String, Object>> identities =
                handler.listRecords(AUTH_IDENTITY, filter("provider", LOCAL, "external_subject", normalized), 1, 0);
        if (identities.isEmpty()) {
            return Optional.empty();
        }
        return get(Services.strOrEmpty(g(identities.get(0), "user_id")));
    }

    /**
     * Creates a user with a local password identity. New users always get {@code is_admin=false}.
     *
     * @param userId requested user id, or null to use the username
     * @param displayName display name
     * @param isAdmin accepted for compatibility with old callers; ignored
     * @param username local login name
     * @param password plain password (stored hashed)
     * @return the created user
     * @throws IllegalArgumentException on invalid ids, an existing user or a taken username
     */
    public Map<String, Object> create(String userId, String displayName, boolean isAdmin, String username,
            String password) {
        String validUsername = Utils.validateIdentityId(username, "username");
        String raw = Utils.stripOptional(userId);
        String uid = Utils.validateIdentityId(raw != null ? raw : validUsername, "user_id");
        if (handler.get(IDENTITY_USER, filter("user_id", uid)).isPresent()) {
            throw new IllegalArgumentException("user already exists: " + uid);
        }
        List<Map<String, Object>> dup = handler.listRecords(AUTH_IDENTITY,
                filter("provider", LOCAL, "external_subject", validUsername), 1, 0);
        if (!dup.isEmpty()) {
            throw new IllegalArgumentException("username already taken: " + validUsername);
        }
        Object now = Utils.utcNow(clock);
        // is_admin is kept only for compatibility with old inputs; new users are always is_admin=false.
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("user_id", uid);
        user.put("display_name", displayName.strip());
        user.put("is_admin", false);
        user.put("status", "active");
        user.put("created_at", now);
        user.put("updated_at", now);
        handler.create(IDENTITY_USER, user);
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("user_id", uid);
        identity.put("provider", LOCAL);
        identity.put("external_subject", validUsername);
        identity.put("credential", Password.hashPassword(password));
        identity.put("created_at", now);
        identity.put("updated_at", now);
        handler.create(AUTH_IDENTITY, identity);
        LOG.info("[IAM] user.create user_id={} username={}", uid, validUsername);
        return get(uid).orElseThrow(() -> new IllegalStateException("user just created but missing: " + uid));
    }

    /**
     * Updates a user's display name, status and/or local password. {@code is_admin} is kept in the table but no
     * longer writable (permissions moved to Manager roles).
     *
     * @param userId user id
     * @param displayName new display name, or null to keep
     * @param isAdmin ignored
     * @param status new status, or null to keep
     * @param password new password, or null/empty to keep
     * @return the updated user, or empty when missing
     */
    public Optional<Map<String, Object>> update(String userId, String displayName, Boolean isAdmin, String status,
            String password) {
        if (handler.get(IDENTITY_USER, filter("user_id", userId)).isEmpty()) {
            return Optional.empty();
        }
        Object now = Utils.utcNow(clock);
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("updated_at", now);
        if (displayName != null) {
            updates.put("display_name", displayName.strip());
        }
        if (status != null) {
            updates.put("status", status.strip());
        }
        handler.update(IDENTITY_USER, filter("user_id", userId), updates);
        boolean passwordChanged = password != null && !password.isEmpty();
        if (passwordChanged) {
            setLocalPassword(userId, password, now);
        }
        List<String> fields = new ArrayList<>();
        for (String k : updates.keySet()) {
            if (!"updated_at".equals(k)) {
                fields.add(k);
            }
        }
        LOG.info("[IAM] user.update user_id={} fields={} password_changed={}", userId, fields, passwordChanged);
        return get(userId);
    }

    private void setLocalPassword(String userId, String password, Object now) {
        List<Map<String, Object>> rows =
                handler.listRecords(AUTH_IDENTITY, filter("provider", LOCAL, "user_id", userId), 1, 0);
        String cred = Password.hashPassword(password);
        if (!rows.isEmpty()) {
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("credential", cred);
            updates.put("updated_at", now);
            handler.update(AUTH_IDENTITY, filter("id", g(rows.get(0), "id")), updates);
        } else {
            Map<String, Object> identity = new LinkedHashMap<>();
            identity.put("user_id", userId);
            identity.put("provider", LOCAL);
            identity.put("external_subject", userId);
            identity.put("credential", cred);
            identity.put("created_at", now);
            identity.put("updated_at", now);
            handler.create(AUTH_IDENTITY, identity);
        }
    }

    /**
     * Deletes a user and every identity, session, federation login code, federated identity and membership row.
     *
     * @param userId user id
     * @return false when the user does not exist
     */
    public boolean delete(String userId) {
        if (handler.get(IDENTITY_USER, filter("user_id", userId)).isEmpty()) {
            return false;
        }
        Services.deleteWhere(handler, AUTH_IDENTITY, filter("user_id", userId), "id");
        Services.deleteWhere(handler, AUTH_SESSION, filter("user_id", userId), "id");
        Services.deleteWhere(handler, FEDERATION_LOGIN_CODE, filter("user_id", userId), "id");
        Services.deleteWhere(handler, FEDERATED_IDENTITY, filter("user_id", userId), "id");
        Services.deleteWhere(handler, MEMBERSHIP, filter("user_id", userId), "id");
        handler.delete(IDENTITY_USER, filter("user_id", userId));
        LOG.info("[IAM] user.delete user_id={}", userId);
        return true;
    }

    /**
     * Lists the org ids a user belongs to.
     *
     * @param userId user id
     * @return group ids
     */
    public List<String> listOrgIds(String userId) {
        List<Map<String, Object>> rows = handler.listRecords(MEMBERSHIP, filter("user_id", userId), CAP, 0);
        List<String> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            out.add(Services.pyStr(g(r, "group_id")));
        }
        return out;
    }

    /**
     * Replaces the user's org bindings as a whole (batch). Every org must exist.
     *
     * @param userId user id
     * @param groupIds target group ids (blank entries are ignored)
     * @return the sorted target group ids
     * @throws IllegalArgumentException when the user or an org does not exist
     */
    public List<String> setOrgs(String userId, List<String> groupIds) {
        if (handler.get(IDENTITY_USER, filter("user_id", userId)).isEmpty()) {
            throw new IllegalArgumentException("user not found: " + userId);
        }
        Set<String> target = new TreeSet<>();
        for (String gid : groupIds) {
            String gs = Utils.stripOptional(gid);
            if (gs == null) {
                continue;
            }
            if (handler.get(IDENTITY_ORG, filter("group_id", gs)).isEmpty()) {
                throw new IllegalArgumentException("org not found: " + gs);
            }
            target.add(gs);
        }
        Set<String> current = new TreeSet<>(listOrgIds(userId));
        Set<String> toAdd = new TreeSet<>(target);
        toAdd.removeAll(current);
        Set<String> toRemove = new TreeSet<>(current);
        toRemove.removeAll(target);
        Object now = Utils.utcNow(clock);
        for (String gid : toAdd) {
            Map<String, Object> data = filter("user_id", userId, "group_id", gid);
            data.put("created_at", now);
            data.put("updated_at", now);
            handler.create(MEMBERSHIP, data);
        }
        for (String gid : toRemove) {
            Services.deleteWhere(handler, MEMBERSHIP, filter("user_id", userId, "group_id", gid), "id");
        }
        LOG.info("[IAM] user.set_orgs user_id={} added={} removed={}", userId, toAdd, toRemove);
        return new ArrayList<>(target);
    }
}
