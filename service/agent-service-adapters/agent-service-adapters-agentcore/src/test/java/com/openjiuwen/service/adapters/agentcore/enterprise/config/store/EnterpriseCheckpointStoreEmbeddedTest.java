/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.store.kv.DbBasedKVStore;
import com.openjiuwen.core.session.checkpointer.CheckpointerConfig;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.PersistenceCheckpointer;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseCheckpointStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Verifies the checkpoint store against an embedded database: the table is created on first use, a checkpoint
 * larger than the old column limit is stored whole, connections return to the pool, and Agent Core accepts the
 * configuration.
 */
class EnterpriseCheckpointStoreEmbeddedTest {

    private GatewayDataSource dataSource;

    @AfterEach
    void closePool() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void checkpointsRoundTripThroughTheGatewayTable() throws Exception {
        String url = "jdbc:h2:mem:checkpoints-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        dataSource = new GatewayDataSource(new GatewayConnectionPool(() -> DriverManager.getConnection(url, "sa", ""),
                2, Duration.ofSeconds(2)));
        EnterpriseCheckpointStore store = EnterpriseCheckpointStore.of(dataSource);
        String checkpoint = "c".repeat(20_000);

        store.kvStore().set("agent:session-1", checkpoint).join();

        assertThat(store.kvStore().get("agent:session-1").join()).isEqualTo(checkpoint);
        try (var connection = DriverManager.getConnection(url, "sa", "");
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT COUNT(*) FROM kv_store")) {
            rows.next();
            assertThat(rows.getInt(1)).isEqualTo(1);
        }
        // A second store over the same database reads what the first wrote: the state lives in the database,
        // not in the process.
        DbBasedKVStore secondPod = new DbBasedKVStore(dataSource);
        assertThat(secondPod.get("agent:session-1").join()).isEqualTo(checkpoint);
    }

    @Test
    void agentCoreBuildsTheCheckpointerFromTheStoreConfiguration() throws Exception {
        dataSource = new GatewayDataSource(new GatewayConnectionPool(
                () -> DriverManager.getConnection("jdbc:h2:mem:checkpointer-config-" + UUID.randomUUID(), "sa", ""),
                1, Duration.ofSeconds(2)));
        EnterpriseCheckpointStore store = EnterpriseCheckpointStore.of(dataSource);

        Map<String, Object> config = store.toCheckpointerConfig();

        assertThat(config).containsEntry("type", "persistence");
        assertThat(config.get("conf")).isEqualTo(Map.of("kv_store", store.kvStore()));
        // Agent Core resolves the configuration to its persistent checkpointer, the class Python's enterprise
        // edition builds over the shared database client.
        assertThat(CheckpointerFactory.create(CheckpointerConfig.fromMap(config)))
                .isInstanceOf(PersistenceCheckpointer.class);
        assertThat(store.isEnabled()).isTrue();
        assertThat(store.type()).isEqualTo("gateway_db");
    }

    @Test
    void aPersonalEditionKeepsItsCheckpointsInTheProcess() {
        EnterpriseCheckpointStore store = EnterpriseCheckpointStore.disabled();

        assertThat(store.isEnabled()).isFalse();
        assertThat(store.kvStore()).isNull();
    }

    @Test
    void aConnectionGoesBackToThePoolInsteadOfBeingClosed() throws Exception {
        String url = "jdbc:h2:mem:checkpoints-pool-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        dataSource = new GatewayDataSource(new GatewayConnectionPool(
                () -> DriverManager.getConnection(url, "sa", ""), 1, Duration.ofMillis(200)));

        for (int round = 0; round < 3; round++) {
            dataSource.getConnection().close();
        }
        java.sql.Connection pooled = dataSource.getConnection();
        pooled.close();
        // The one connection of the pool is available again; a second close of the same handle is harmless.
        pooled.close();
        try (java.sql.Connection reused = dataSource.getConnection()) {
            assertThat(reused.isClosed()).isFalse();
        }
    }

    @Test
    void aClosedPoolRefusesToHandOutConnections() throws Exception {
        dataSource = new GatewayDataSource(new GatewayConnectionPool(
                () -> DriverManager.getConnection("jdbc:h2:mem:checkpoints-closed-" + UUID.randomUUID(), "sa", ""),
                1, Duration.ofSeconds(1)));
        dataSource.close();

        assertThatThrownBy(dataSource::getConnection).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }
}
