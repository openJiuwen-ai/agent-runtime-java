/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceaccess;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/instance_access/instance_grant_service.py.
 *
 * <p>Python {@code class InstanceGrantService}: instance admission bindings ({@code instance_grant}). Also usable
 * outside Spring as {@code new InstanceGrantService(handler)}, like the Python constructor.
 *
 * @since 2026-12-18
 */
@Service
public class InstanceGrantService {
    private static final String TABLE = InstanceGrantServiceModule.TABLE;

    private static final int CAP = InstanceGrantServiceModule.CAP;

    private final DbHandler h;

    private final InstanceGrantServiceModule module;

    private final Clock clock;

    /**
     * Creates the service with the system UTC clock.
     *
     * @param handler database handler
     */
    public InstanceGrantService(DbHandler handler) {
        this(handler, Clock.systemUTC());
    }

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param clock time source for {@code utc_now()} (timestamps and grant expiry checks)
     */
    @Autowired
    public InstanceGrantService(DbHandler handler, Clock clock) {
        this.h = handler;
        this.clock = clock;
        this.module = new InstanceGrantServiceModule(handler, clock);
    }

    /**
     * Python {@code list_grants(cluster_id, subject_type)}.
     *
     * @param clusterId instance id
     * @param subjectType subject type
     * @return grant views
     */
    public List<Map<String, Object>> listGrants(String clusterId, String subjectType) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("subject_type", subjectType);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : h.listRecords(TABLE, filters, CAP, 0)) {
            out.add(InstanceGrantServiceModule.grantOut(row));
        }
        return out;
    }

    /**
     * Python {@code list_subject_ids(cluster_id, subject_type)}.
     *
     * @param clusterId instance id
     * @param subjectType subject type
     * @return subject ids of all grants
     */
    public List<String> listSubjectIds(String clusterId, String subjectType) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> grant : listGrants(clusterId, subjectType)) {
            out.add(pyStr(grant.get("subject_id")));
        }
        return out;
    }

    /**
     * Python {@code bind(cluster_id, subject_type, entity_ids, ...)}: adds missing grants.
     *
     * @param clusterId instance id
     * @param subjectType subject type
     * @param entityIds subject ids (blank ids are ignored)
     * @param options grant attributes
     * @return {@code {"added": [...], "skipped": [...]}}
     * @throws IllegalArgumentException when the login policy is invalid
     */
    public Map<String, Object> bind(String clusterId, String subjectType, Collection<?> entityIds,
            InstanceGrantServiceModule.GrantOptions options) {
        String policy = InstanceGrantServiceModule.normalizeLoginPolicy(options.loginPolicy());
        InstanceGrantServiceModule.GrantOptions normalized = options.withLoginPolicy(policy);
        List<String> added = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Object raw : entityIds) {
            String eid = String.valueOf(raw).strip();
            if (eid.isEmpty()) {
                continue;
            }
            Map<String, Object> filters = InstanceGrantServiceModule.subjectFilters(clusterId, subjectType, eid);
            if (h.get(TABLE, filters).isPresent()) {
                skipped.add(eid);
                continue;
            }
            module.ensureInstanceGrant(h, clusterId, subjectType, eid, normalized);
            added.add(eid);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("added", added);
        out.put("skipped", skipped);
        return out;
    }

    /**
     * Python {@code update_grant(cluster_id, subject_type, subject_id, ...)}.
     *
     * @param clusterId instance id
     * @param subjectType subject type
     * @param subjectId subject id
     * @param patch fields to change
     * @return the updated grant view, empty when no grant exists
     * @throws IllegalArgumentException when the login policy is invalid
     */
    public Optional<Map<String, Object>> updateGrant(String clusterId, String subjectType, String subjectId,
            GrantPatch patch) {
        String sid = String.valueOf(subjectId).strip();
        Optional<Map<String, Object>> row = h.get(TABLE,
                InstanceGrantServiceModule.subjectFilters(clusterId, subjectType, sid));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> changes = new HashMap<>();
        changes.put("updated_at", Utils.utcNow(clock));
        if (patch.enabled() != null) {
            changes.put("enabled", patch.enabled());
        }
        if (patch.loginPolicy() != null) {
            changes.put("login_policy", InstanceGrantServiceModule.normalizeLoginPolicy(patch.loginPolicy()));
        }
        if (patch.clearExpiresAt()) {
            changes.put("expires_at", null);
        } else if (patch.expiresAt() != null) {
            changes.put("expires_at", patch.expiresAt());
        }
        if (patch.grantedBy() != null) {
            changes.put("granted_by", Utils.stripOptional(patch.grantedBy()));
        }
        Map<String, Object> byId = new HashMap<>();
        byId.put("id", InstanceGrantServiceModule.g(row.get(), "id"));
        h.update(TABLE, byId, changes);
        return h.get(TABLE, byId).map(InstanceGrantServiceModule::grantOut);
    }

    /**
     * Python {@code unbind(cluster_id, subject_type, entity_ids)}.
     *
     * @param clusterId instance id
     * @param subjectType subject type
     * @param entityIds subject ids
     * @return {@code {"removed": [...]}} with the ids that had grants
     */
    public Map<String, Object> unbind(String clusterId, String subjectType, Collection<?> entityIds) {
        List<String> removed = new ArrayList<>();
        for (Object raw : entityIds) {
            String eid = String.valueOf(raw).strip();
            if (eid.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> rows = h.listRecords(TABLE,
                    InstanceGrantServiceModule.subjectFilters(clusterId, subjectType, eid), CAP, 0);
            for (Map<String, Object> r : rows) {
                Map<String, Object> byId = new HashMap<>();
                byId.put("id", InstanceGrantServiceModule.g(r, "id"));
                h.delete(TABLE, byId);
            }
            if (!rows.isEmpty()) {
                removed.add(eid);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("removed", removed);
        return out;
    }

    /**
     * Python {@code list_instances_for(subject_type, entity_ids)}: active grants of each subject.
     *
     * @param subjectType subject type
     * @param entityIds subject ids
     * @return subject id to the instance ids it is admitted to
     */
    public Map<String, List<String>> listInstancesFor(String subjectType, Collection<?> entityIds) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Object e : entityIds) {
            String eid = String.valueOf(e).strip();
            if (!eid.isEmpty()) {
                out.put(eid, new ArrayList<>());
            }
        }
        if (out.isEmpty()) {
            return out;
        }
        Map<String, Object> filters = new HashMap<>();
        filters.put("subject_type", subjectType);
        for (Map<String, Object> r : h.listRecords(TABLE, filters, CAP, 0)) {
            if (!InstanceGrantServiceModule.active(r, clock)) {
                continue;
            }
            List<String> clusters = out.get(pyStr(InstanceGrantServiceModule.g(r, "subject_id")));
            if (clusters != null) {
                clusters.add(pyStr(InstanceGrantServiceModule.g(r, "cluster_id")));
            }
        }
        return out;
    }

    /**
     * Python {@code is_admitted(cluster_id, user_id, member_groups)}: admitted when an enabled, unexpired grant
     * matches the user or one of its groups; {@code deny} wins over {@code allow}.
     *
     * @param clusterId instance id
     * @param userId user id
     * @param memberGroups the user's group ids
     * @return whether the user may use the instance
     */
    public boolean isAdmitted(String clusterId, String userId, Set<String> memberGroups) {
        List<Map<String, Object>> matched = new ArrayList<>();
        h.get(TABLE, InstanceGrantServiceModule.subjectFilters(clusterId, InstanceGrantServiceModule.SUBJECT_USER,
                userId)).filter(r -> InstanceGrantServiceModule.active(r, clock)).ifPresent(matched::add);
        for (String gid : memberGroups) {
            h.get(TABLE, InstanceGrantServiceModule.subjectFilters(clusterId, InstanceGrantServiceModule.SUBJECT_ORG,
                    gid)).filter(r -> InstanceGrantServiceModule.active(r, clock)).ifPresent(matched::add);
        }
        if (matched.isEmpty()) {
            return false;
        }
        for (Map<String, Object> r : matched) {
            if (InstanceGrantServiceModule.LOGIN_POLICY_DENY.equals(InstanceGrantServiceModule.loginPolicyOf(r))) {
                return false;
            }
        }
        for (Map<String, Object> r : matched) {
            if (InstanceGrantServiceModule.LOGIN_POLICY_ALLOW.equals(InstanceGrantServiceModule.loginPolicyOf(r))) {
                return true;
            }
        }
        return false;
    }

    /** Python {@code str(value)} for scalar column values ({@code None} renders as {@code "None"}). */
    private static String pyStr(Object value) {
        return value == null ? "None" : String.valueOf(value);
    }

    /**
     * Keyword arguments of {@code update_grant}.
     *
     * @param enabled new enabled flag, {@code null} keeps it
     * @param loginPolicy new policy, {@code null} keeps it
     * @param expiresAt new expiry, {@code null} keeps it (unless {@code clearExpiresAt})
     * @param clearExpiresAt clears the expiry
     * @param grantedBy new grantor, {@code null} keeps it
     */
    public record GrantPatch(Boolean enabled, String loginPolicy, OffsetDateTime expiresAt, boolean clearExpiresAt,
            String grantedBy) {
    }
}
