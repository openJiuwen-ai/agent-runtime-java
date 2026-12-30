/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.server.agent.AgentServerHandler;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Verifies the edition rule of the session permission selection: a personal request keeps its choice, an
 * enterprise request ignores it, as the Python enterprise runtime does. The lending rule of the routing handler
 * is covered by {@code PooledTurnFactoryTest}.
 */
class AgentServerConfigurationTest {
    @Test
    void aPersonalRequestKeepsItsFullAccessChoice() {
        ServeRequest request = new ServeRequest();
        request.setMetadata(metadata(null, SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS));

        assertThat(AgentServerConfiguration.effectivePermissionProfile(request))
                .isEqualTo(SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS);
    }

    @Test
    void anEnterpriseRequestIgnoresItsFullAccessChoice() {
        ServeRequest request = new ServeRequest();
        request.setMetadata(metadata("tenant-key", SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS));

        assertThat(AgentServerConfiguration.effectivePermissionProfile(request))
                .isEqualTo(SessionMetadata.PermissionSelection.PROFILE_DEFAULT);
    }

    @Test
    void aRequestWithoutAChoiceUsesTheDefaultProfile() {
        ServeRequest request = new ServeRequest();
        request.setMetadata(metadata("tenant-key", null));

        assertThat(AgentServerConfiguration.effectivePermissionProfile(request))
                .isEqualTo(SessionMetadata.PermissionSelection.PROFILE_DEFAULT);
    }

    private static Map<String, Object> metadata(String tenantKey, String permissionProfile) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (tenantKey != null) {
            metadata.put(AgentServerHandler.TENANT_KEY_KEY, tenantKey);
        }
        if (permissionProfile != null) {
            metadata.put(SessionMetadata.PermissionSelection.KEY, permissionProfile);
        }
        return metadata;
    }
}
