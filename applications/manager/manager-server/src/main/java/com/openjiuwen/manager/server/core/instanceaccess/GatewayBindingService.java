/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceaccess;

import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/instance_access/instance_grant_service.py.
 *
 * <p>Python {@code class GatewayBindingService}: {@code instance_grant} view with a fixed {@code subject_type},
 * compatible with the former user/org gateway API. Obtain instances through
 * {@link InstanceGrantServiceModule#userGatewayService} / {@link InstanceGrantServiceModule#orgGatewayService}.
 *
 * @since 2026-12-18
 */
public class GatewayBindingService {
    private final InstanceGrantService svc;

    private final String subjectType;

    /**
     * Creates the view.
     *
     * @param handler database handler
     * @param subjectType {@code user} or {@code org}
     */
    public GatewayBindingService(DbHandler handler, String subjectType) {
        this.svc = new InstanceGrantService(handler);
        this.subjectType = subjectType;
    }

    /**
     * Python {@code list_members(cluster_id)}.
     *
     * @param clusterId instance id
     * @return bound subject ids
     */
    public List<String> listMembers(String clusterId) {
        return svc.listSubjectIds(clusterId, subjectType);
    }

    /**
     * Python {@code list_grants(cluster_id)}.
     *
     * @param clusterId instance id
     * @return grant views
     */
    public List<Map<String, Object>> listGrants(String clusterId) {
        return svc.listGrants(clusterId, subjectType);
    }

    /**
     * Python {@code bind(cluster_id, entity_ids, ...)}.
     *
     * @param clusterId instance id
     * @param entityIds subject ids
     * @param options grant attributes
     * @return {@code {"added": [...], "skipped": [...]}}
     * @throws IllegalArgumentException when the login policy is invalid
     */
    public Map<String, Object> bind(String clusterId, Collection<?> entityIds,
            InstanceGrantServiceModule.GrantOptions options) {
        return svc.bind(clusterId, subjectType, entityIds, options);
    }

    /**
     * Python {@code update_grant(cluster_id, subject_id, ...)}.
     *
     * @param clusterId instance id
     * @param subjectId subject id
     * @param patch fields to change
     * @return the updated grant, empty when not found
     * @throws IllegalArgumentException when the login policy is invalid
     */
    public Optional<Map<String, Object>> updateGrant(String clusterId, String subjectId,
            InstanceGrantService.GrantPatch patch) {
        return svc.updateGrant(clusterId, subjectType, subjectId, patch);
    }

    /**
     * Python {@code unbind(cluster_id, entity_ids)}.
     *
     * @param clusterId instance id
     * @param entityIds subject ids
     * @return {@code {"removed": [...]}}
     */
    public Map<String, Object> unbind(String clusterId, Collection<?> entityIds) {
        return svc.unbind(clusterId, subjectType, entityIds);
    }

    /**
     * Python {@code list_instances_for(entity_ids)}.
     *
     * @param entityIds subject ids
     * @return subject id to admitted instance ids
     */
    public Map<String, List<String>> listInstancesFor(Collection<?> entityIds) {
        return svc.listInstancesFor(subjectType, entityIds);
    }
}
