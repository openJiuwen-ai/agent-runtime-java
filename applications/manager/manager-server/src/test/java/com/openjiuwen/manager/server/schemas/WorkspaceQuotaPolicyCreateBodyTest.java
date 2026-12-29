/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Tests for the quota request bodies ported from manager_server/schemas/quota_schemas.py: defaults, the
 * {@code extra="forbid"} model config and the {@code limit_bytes} bounds (QUOTA_MAX_BYTES, -1 for unlimited).
 *
 * @since 2026-12-18
 */
class WorkspaceQuotaPolicyCreateBodyTest {
    @Test
    void bind_minimalPayload_pythonDefaults() {
        WorkspaceQuotaPolicyCreateBody body = SchemaTestSupport.bind(
            Map.of("policy_name", "p", "limit_bytes", -1), WorkspaceQuotaPolicyCreateBody.class);
        assertThat(SchemaTestSupport.violatedFields(body)).isEmpty();
        assertThat(body.priority()).isZero();
        assertThat(body.softPercent()).isEqualTo(80);
        assertThat(body.hardPercent()).isEqualTo(100);
    }

    @Test
    void bind_limitBytesBounds_enforced() {
        WorkspaceQuotaPolicyCreateBody max = SchemaTestSupport.bind(
            Map.of("policy_name", "p", "limit_bytes", CommonSchemas.QUOTA_MAX_BYTES),
            WorkspaceQuotaPolicyCreateBody.class);
        assertThat(SchemaTestSupport.violatedFields(max)).isEmpty();
        WorkspaceQuotaPolicyCreateBody over = SchemaTestSupport.bind(
            Map.of("policy_name", "p", "limit_bytes", CommonSchemas.QUOTA_MAX_BYTES + 1),
            WorkspaceQuotaPolicyCreateBody.class);
        assertThat(SchemaTestSupport.violatedFields(over)).containsExactly("limit_bytes");
        WorkspaceQuotaPolicyCreateBody missing = SchemaTestSupport.bind(
            Map.of("policy_name", "p"), WorkspaceQuotaPolicyCreateBody.class);
        assertThat(SchemaTestSupport.violatedFields(missing)).containsExactly("limit_bytes");
    }

    @Test
    void bind_extraKey_rejected() {
        assertThatThrownBy(() -> SchemaTestSupport.bind(
            Map.of("policy_name", "p", "limit_bytes", 1, "bogus", 1), WorkspaceQuotaPolicyCreateBody.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("bogus");
        assertThatThrownBy(() -> SchemaTestSupport.bind(Map.of("bogus", 1), TeamQuotaPolicyUpsertBody.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("bogus");
        assertThatThrownBy(() -> SchemaTestSupport.bind(Map.of("bogus", 1), TeamSwarmflowPolicyUpsertBody.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("bogus");
    }

    @Test
    void teamQuotaUpsert_defaults_matchPython() {
        TeamQuotaPolicyUpsertBody body = SchemaTestSupport.bind(Map.of(), TeamQuotaPolicyUpsertBody.class);
        assertThat(body.policyName()).isEqualTo("team-quota");
        assertThat(body.maxTeamsPerUser()).isEqualTo(5);
        assertThat(body.maxTeammatesPerTeam()).isEqualTo(5);
        assertThat(body.maxTeamsPerOrg()).isZero();
        assertThat(body.enabled()).isTrue();
        assertThat(SchemaTestSupport.bind(Map.of(), TeamSwarmflowPolicyUpsertBody.class).policyName())
            .isEqualTo("team-swarmflow");
    }
}
