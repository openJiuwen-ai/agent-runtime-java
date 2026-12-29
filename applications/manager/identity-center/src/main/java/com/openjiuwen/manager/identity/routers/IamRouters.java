/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import com.openjiuwen.manager.identity.core.iam.OrgService;
import com.openjiuwen.manager.identity.core.iam.UserService;
import com.openjiuwen.manager.identity.schemas.AddMembersBody;
import com.openjiuwen.manager.identity.schemas.OrgCreateBody;
import com.openjiuwen.manager.identity.schemas.OrgListQuery;
import com.openjiuwen.manager.identity.schemas.OrgUpdateBody;
import com.openjiuwen.manager.identity.schemas.SetMembershipBody;
import com.openjiuwen.manager.identity.schemas.UserBatchItem;
import com.openjiuwen.manager.identity.schemas.UserCreateBody;
import com.openjiuwen.manager.identity.schemas.UserListQuery;
import com.openjiuwen.manager.identity.schemas.UserUpdateBody;
import com.openjiuwen.manager.identity.schemas.UsersBatchCreateBody;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of identity_center/routers/iam_routers.py.
 *
 * <p>Directory APIs ({@code org_router} mounted at {@code /v1/orgs}, {@code user_router} at {@code /v1/users})
 * guarded by the caller's current management eligibility ({@code require_admin}, applied by
 * {@link IamRoutersAdminGuard}). {@code HTTPException(status, detail)} is raised as
 * {@link ResponseStatusException} whose reason is the FastAPI {@code detail}; service validation errors
 * ({@code ValueError}, ported as {@link IllegalArgumentException}) become 400 with the message as detail.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/v1")
public class IamRouters {
    private static final String ORG_NOT_FOUND = "org not found";

    private static final String USER_NOT_FOUND = "user not found";

    private final OrgService orgService;

    private final UserService userService;

    /**
     * Creates the routers.
     *
     * @param orgService org directory service
     * @param userService user directory service
     */
    public IamRouters(OrgService orgService, UserService userService) {
        this.orgService = orgService;
        this.userService = userService;
    }

    private static ResponseStatusException bad(IllegalArgumentException exc) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, exc.getMessage(), exc);
    }

    private static ResponseStatusException notFound(String detail) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, detail);
    }

    private static Map<String, Object> single(String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(key, value);
        return out;
    }

    // ============== Orgs (admin) ==============

    /**
     * {@code GET /v1/orgs/}: lists orgs.
     *
     * @param query paging/search/sort query
     * @return page body
     */
    @GetMapping({"/orgs", "/orgs/"})
    public Map<String, Object> listOrgs(@Valid @ModelAttribute OrgListQuery query) {
        return orgService.list(query.page(), query.pageSize(), query.search(), query.status(), query.sortBy(),
                query.sortOrder());
    }

    /**
     * {@code POST /v1/orgs/}: creates an org.
     *
     * @param body request body
     * @return the created org
     */
    @PostMapping({"/orgs", "/orgs/"})
    public Map<String, Object> createOrg(@Valid @RequestBody OrgCreateBody body) {
        try {
            return orgService.create(body.groupId(), body.displayName());
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
    }

    /**
     * {@code GET /v1/orgs/{group_id}}: reads one org.
     *
     * @param groupId group id
     * @return the org
     */
    @GetMapping("/orgs/{group_id}")
    public Map<String, Object> getOrg(@PathVariable("group_id") String groupId) {
        return orgService.get(groupId).orElseThrow(() -> notFound(ORG_NOT_FOUND));
    }

    /**
     * {@code PATCH /v1/orgs/{group_id}}: updates an org.
     *
     * @param groupId group id
     * @param body request body
     * @return the updated org
     */
    @PatchMapping("/orgs/{group_id}")
    public Map<String, Object> updateOrg(@PathVariable("group_id") String groupId,
            @Valid @RequestBody OrgUpdateBody body) {
        return orgService.update(groupId, body.displayName(), body.status())
                .orElseThrow(() -> notFound(ORG_NOT_FOUND));
    }

    /**
     * {@code GET /v1/orgs/{group_id}/members}: lists org members.
     *
     * @param groupId group id ({@code __none__} = users without any org)
     * @return {@code {"users": [...]}}
     */
    @GetMapping("/orgs/{group_id}/members")
    public Map<String, Object> listOrgMembers(@PathVariable("group_id") String groupId) {
        return single("users", orgService.listMembers(groupId));
    }

    /**
     * {@code POST /v1/orgs/{group_id}/members}: adds users to an org.
     *
     * @param groupId group id
     * @param body request body
     * @return {@code {"added": [...]}}
     */
    @PostMapping("/orgs/{group_id}/members")
    public Map<String, Object> addOrgMembers(@PathVariable("group_id") String groupId,
            @Valid @RequestBody AddMembersBody body) {
        try {
            return single("added", orgService.addMembers(groupId, body.userIds()));
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
    }

    /**
     * {@code DELETE /v1/orgs/{group_id}/members/{user_id}}: removes a user from an org.
     *
     * @param groupId group id
     * @param userId user id
     * @return {@code {"removed": true}}
     */
    @DeleteMapping("/orgs/{group_id}/members/{user_id}")
    public Map<String, Object> removeOrgMember(@PathVariable("group_id") String groupId,
            @PathVariable("user_id") String userId) {
        try {
            orgService.removeMember(groupId, userId);
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
        return single("removed", true);
    }

    /**
     * {@code DELETE /v1/orgs/{group_id}}: deletes an org.
     *
     * @param groupId group id
     * @return {@code {"deleted": true}}
     */
    @DeleteMapping("/orgs/{group_id}")
    public Map<String, Object> deleteOrg(@PathVariable("group_id") String groupId) {
        boolean ok;
        try {
            ok = orgService.delete(groupId);
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
        if (!ok) {
            throw notFound(ORG_NOT_FOUND);
        }
        return single("deleted", true);
    }

    // ============== Users (admin) ==============

    /**
     * {@code GET /v1/users/}: lists users.
     *
     * @param query paging/filter/search/sort query
     * @return page body
     */
    @GetMapping({"/users", "/users/"})
    public Map<String, Object> listUsers(@Valid @ModelAttribute UserListQuery query) {
        return userService.list(query.page(), query.pageSize(), new UserService.ListOptions(query.search(),
                query.status(), query.isAdmin(), query.sortBy(), query.sortOrder()));
    }

    /**
     * {@code POST /v1/users/}: creates a user.
     *
     * @param body request body
     * @return the created user
     */
    @PostMapping({"/users", "/users/"})
    public Map<String, Object> createUser(@Valid @RequestBody UserCreateBody body) {
        try {
            return userService.create(body.userId(), body.displayName(), body.isAdmin(), body.username(),
                    body.password());
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
    }

    /**
     * {@code POST /v1/users/batch}: batch-creates users (the frontend parses Excel/CSV and submits JSON).
     *
     * <p>Rows are processed one by one with partial success: a failed user creation (duplicate / missing fields)
     * only marks that row with an error; an invalid org or a failure while binding orgs only ignores that org and
     * leaves the user in "no org" (with a warning), and never fails the user creation.
     *
     * @param body request body
     * @return {@code {"summary": {...}, "results": [...]}}
     */
    @PostMapping("/users/batch")
    public Map<String, Object> batchCreateUsers(@Valid @RequestBody UsersBatchCreateBody body) {
        List<UserBatchItem> users = body.users();
        // Resolve names and IDs across all directory pages before creating users.
        List<Map<String, Object>> orgs = new ArrayList<>();
        boolean anyOrgs = false;
        for (UserBatchItem item : users) {
            if (!item.orgs().isEmpty()) {
                anyOrgs = true;
                break;
            }
        }
        if (anyOrgs) {
            int page = 1;
            while (true) {
                Map<String, Object> response = orgService.list(page, 200, null, null, "group_id", "asc");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) response.get("items");
                orgs.addAll(items);
                long total = ((Number) response.get("total")).longValue();
                if (orgs.size() >= total || items.isEmpty()) {
                    break;
                }
                page += 1;
            }
        }
        Set<Object> validIds = new HashSet<>();
        Map<Object, Object> nameToId = new HashMap<>();
        for (Map<String, Object> org : orgs) {
            validIds.add(org.get("group_id"));
            Object displayName = org.get("display_name");
            if (displayName != null && !displayName.toString().isEmpty()) {
                nameToId.put(displayName, org.get("group_id"));
            }
        }

        List<Map<String, Object>> results = new ArrayList<>();
        int okCount = 0;
        for (int idx = 0; idx < users.size(); idx++) {
            UserBatchItem item = users.get(idx);
            int row = idx + 1;
            Map<String, Object> created;
            try {
                String display = item.displayName() == null || item.displayName().isEmpty()
                        ? item.username() : item.displayName();
                created = userService.create(null, display.strip(), item.isAdmin(), item.username(),
                        item.password());
            } catch (IllegalArgumentException exc) {
                Map<String, Object> failed = new LinkedHashMap<>();
                failed.put("row", row);
                failed.put("username", item.username());
                failed.put("ok", false);
                failed.put("error", exc.getMessage());
                results.add(failed);
                continue;
            }
            String uid = (String) created.get("user_id");
            List<String> warnings = new ArrayList<>();
            List<String> resolved = new ArrayList<>();
            for (String token : item.orgs()) {
                String tok = String.valueOf(token).strip();
                if (tok.isEmpty()) {
                    continue;
                }
                Object gid = validIds.contains(tok) ? tok : nameToId.get(tok);
                if (gid != null && !gid.toString().isEmpty()) {
                    resolved.add(gid.toString());
                } else {
                    warnings.add("组织 '" + tok + "' 不存在，已忽略");
                }
            }
            if (!resolved.isEmpty()) {
                try {
                    userService.setOrgs(uid, resolved);
                } catch (IllegalArgumentException exc) {
                    // Edge case: the user still lands in "no org"; the row does not fail.
                    warnings.add("设置组织失败，已归入无组织：" + exc.getMessage());
                }
            }
            okCount += 1;
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("row", row);
            ok.put("username", item.username());
            ok.put("ok", true);
            ok.put("user_id", uid);
            ok.put("warnings", warnings);
            results.add(ok);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", users.size());
        summary.put("ok", okCount);
        summary.put("failed", users.size() - okCount);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("results", results);
        return out;
    }

    /**
     * {@code GET /v1/users/by-username/{username}}: returns directory metadata for a local username, never
     * credentials.
     *
     * @param username local username
     * @return the user
     */
    @GetMapping("/users/by-username/{username}")
    public Map<String, Object> getUserByUsername(@PathVariable("username") String username) {
        try {
            return userService.getByLocalUsername(username).orElseThrow(() -> notFound(USER_NOT_FOUND));
        } catch (IllegalArgumentException exc) {
            throw bad(exc);
        }
    }

    /**
     * {@code GET /v1/users/{user_id}}: reads one user.
     *
     * @param userId user id
     * @return the user
     */
    @GetMapping("/users/{user_id}")
    public Map<String, Object> getUser(@PathVariable("user_id") String userId) {
        return userService.get(userId).orElseThrow(() -> notFound(USER_NOT_FOUND));
    }

    /**
     * {@code PATCH /v1/users/{user_id}}: updates a user.
     *
     * @param userId user id
     * @param body request body
     * @return the updated user
     */
    @PatchMapping("/users/{user_id}")
    public Map<String, Object> updateUser(@PathVariable("user_id") String userId,
            @Valid @RequestBody UserUpdateBody body) {
        return userService.update(userId, body.displayName(), body.isAdmin(), body.status(), body.password())
                .orElseThrow(() -> notFound(USER_NOT_FOUND));
    }

    /**
     * {@code DELETE /v1/users/{user_id}}: deletes a user.
     *
     * @param userId user id
     * @return {@code {"deleted": true}}
     */
    @DeleteMapping("/users/{user_id}")
    public Map<String, Object> deleteUser(@PathVariable("user_id") String userId) {
        if (!userService.delete(userId)) {
            throw notFound(USER_NOT_FOUND);
        }
        return single("deleted", true);
    }

    /**
     * {@code GET /v1/users/{user_id}/orgs}: lists the user's org ids.
     *
     * @param userId user id
     * @return {@code {"group_ids": [...]}}
     */
    @GetMapping("/users/{user_id}/orgs")
    public Map<String, Object> listUserOrgs(@PathVariable("user_id") String userId) {
        return single("group_ids", userService.listOrgIds(userId));
    }

    /**
     * {@code PUT /v1/users/{user_id}/orgs}: replaces the user's org bindings.
     *
     * @param userId user id
     * @param body request body
     * @return {@code {"group_ids": [...]}}
     */
    @PutMapping("/users/{user_id}/orgs")
    public Map<String, Object> setUserOrgs(@PathVariable("user_id") String userId,
            @Valid @RequestBody SetMembershipBody body) {
        try {
            return single("group_ids", userService.setOrgs(userId, body.groupIds()));
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
    }
}
