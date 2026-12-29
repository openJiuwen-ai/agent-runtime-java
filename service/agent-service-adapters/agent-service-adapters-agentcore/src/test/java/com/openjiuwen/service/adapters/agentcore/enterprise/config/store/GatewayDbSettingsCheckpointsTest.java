/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/** Verifies the environment contract of the checkpoint store against Python's enterprise checkpointer. */
class GatewayDbSettingsCheckpointsTest {

    @Test
    void theCheckpointStoreFollowsTheGatewaySettings() {
        Map<String, String> environment = new HashMap<>(Map.of("GATEWAY_DB_TYPE", "mysql", "GATEWAY_DB_HOST",
                "db.internal", "GATEWAY_DB_NAME", "gateway", "GATEWAY_DB_USER", "gateway_user"));

        GatewayDbSettings settings = GatewayDbSettings.forCheckpoints(environment::get);

        assertThat(settings.isUsable()).isTrue();
        assertThat(settings.jdbcUrl()).isEqualTo("jdbc:mysql://db.internal:3306/gateway");
        assertThat(settings.user()).isEqualTo("gateway_user");
    }

    @Test
    void theCheckpointTypeOverridesTheGatewayType() {
        Map<String, String> environment = new HashMap<>(Map.of("GATEWAY_DB_TYPE", "mysql", "CHECKPOINT_DB_TYPE",
                "postgresql", "GATEWAY_DB_HOST", "db.internal", "GATEWAY_DB_NAME", "gateway"));

        GatewayDbSettings settings = GatewayDbSettings.forCheckpoints(environment::get);

        assertThat(settings.type()).isEqualTo("postgresql");
        assertThat(settings.port()).isEqualTo(5432);
        assertThat(settings.jdbcUrl()).isEqualTo("jdbc:postgresql://db.internal:5432/gateway?currentSchema=public");
    }

    @Test
    void theDatabaseNameDefaultsAndTheCheckpointSchemaOverrides() {
        Map<String, String> environment = new HashMap<>(Map.of("GATEWAY_DB_TYPE", "pg", "GATEWAY_DB_HOST",
                "db.internal", "GATEWAY_DB_PG_SCHEMA", "gateway_schema", "GATEWAY_PG_SCHEMA", "checkpoint_schema"));

        GatewayDbSettings settings = GatewayDbSettings.forCheckpoints(environment::get);

        assertThat(settings.name()).isEqualTo("openjiuwen_gateway");
        assertThat(settings.schema()).isEqualTo("checkpoint_schema");
    }

    @Test
    void anUnrecognizedTypeIsNotUsableAndNeverFallsBack() {
        Map<String, String> environment = Map.of("GATEWAY_DB_TYPE", "sqlite", "GATEWAY_DB_HOST", "db.internal");

        GatewayDbSettings settings = GatewayDbSettings.forCheckpoints(environment::get);

        assertThat(settings.isUsable()).isFalse();
        assertThat(GatewayDbSettings.forCheckpoints(name -> null).isUsable()).isFalse();
    }
}
