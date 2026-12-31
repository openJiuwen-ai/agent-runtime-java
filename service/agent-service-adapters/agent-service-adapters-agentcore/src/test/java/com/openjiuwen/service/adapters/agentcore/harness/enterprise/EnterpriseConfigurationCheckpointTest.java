/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies when the session checkpoints of an edition stay in the process, when they are shared through the
 * gateway database, and when the startup fails because checkpoints would be lost silently.
 */
class EnterpriseConfigurationCheckpointTest {

    private static final EnterpriseEdition ENTERPRISE = EnterpriseEdition.resolve("enterprise", name -> null);
    private static final EnterpriseEdition PERSONAL = EnterpriseEdition.resolve("personal", name -> null);
    private static final Function<String, String> NO_DATABASE = name -> null;

    @Test
    void aPersonalEditionKeepsItsCheckpointsInTheProcess() {
        try (EnterpriseCheckpointStore store = open(PERSONAL, NO_DATABASE, "distributed")) {
            assertThat(store.isEnabled()).isFalse();
        }
    }

    @Test
    void anEnterpriseEditionThatNamesNoDatabaseKeepsItsCheckpointsInTheProcess() {
        try (EnterpriseCheckpointStore store = open(ENTERPRISE, NO_DATABASE, "standalone")) {
            assertThat(store.isEnabled()).isFalse();
        }
    }

    @Test
    void anEnterpriseEditionThatNamesADatabaseItCannotUseFailsToStart() {
        // A type without a host names a database the process cannot open.
        Function<String, String> named = variable -> "GATEWAY_DB_TYPE".equals(variable) ? "mysql" : null;

        assertThatThrownBy(() -> open(ENTERPRISE, named, "standalone"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires a usable checkpoint database");
    }

    @Test
    void podsThatShareStateNeedADatabase() {
        for (String mode : List.of("active-standby", "distributed")) {
            assertThatThrownBy(() -> open(ENTERPRISE, NO_DATABASE, mode))
                    .as("deployment mode %s", mode)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("requires a usable checkpoint database");
        }
    }

    @Test
    void anEnterpriseEditionWithADatabaseSharesItsCheckpoints() {
        Map<String, String> variables = Map.of("GATEWAY_DB_TYPE", "mysql", "GATEWAY_DB_HOST", "db.internal");

        try (EnterpriseCheckpointStore store = open(ENTERPRISE, variables::get, "standalone")) {
            assertThat(store.isEnabled()).isTrue();
        }
    }

    private static EnterpriseCheckpointStore open(EnterpriseEdition edition,
            Function<String, String> environment, String deploymentMode) {
        return EnterpriseConfiguration.openCheckpointStore(edition, environment, deploymentMode, 1);
    }
}
