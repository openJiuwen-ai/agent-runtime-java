/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.core.foundation.store.BaseKVStore;
import com.openjiuwen.core.foundation.store.kv.DbBasedKVStore;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayDataSource;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayDbSettings;

import java.util.Map;

/**
 * The session checkpoint store an enterprise edition shares through the gateway main database.
 *
 * <p>A personal edition keeps its checkpoints in the process. An enterprise edition stores them in the
 * {@code kv_store} table of the gateway database, the table Python's enterprise edition uses, so a session that
 * lands on another pod resumes from the checkpoint the first pod wrote. The table is created on first use.</p>
 *
 * <p>The store is the Java counterpart of the enterprise branch of
 * {@code jiuwenswarm/runtime/checkpointer.py} ({@code _enterprise_db_client}): MySQL, MariaDB and PostgreSQL are
 * supported, and a configuration that cannot open the database fails the startup instead of falling back to a
 * local store.</p>
 *
 * @since 2026-12-25
 */
public final class EnterpriseCheckpointStore implements AutoCloseable {
    /** Checkpointer type token that selects this store. */
    public static final String TYPE = "gateway_db";

    /** Agent Core checkpointer type that persists through a key-value store. */
    public static final String PERSISTENCE_TYPE = "persistence";

    /** Key of the key-value store inside the checkpointer configuration. */
    public static final String KV_STORE_KEY = "kv_store";

    /** Connections the checkpoint pool holds when the deployment does not say. */
    public static final int DEFAULT_MAX_CONNECTIONS = 8;

    private final GatewayDataSource dataSource;
    private final BaseKVStore kvStore;

    private EnterpriseCheckpointStore(GatewayDataSource dataSource) {
        this.dataSource = dataSource;
        this.kvStore = dataSource == null ? null : new DbBasedKVStore(dataSource);
    }

    /**
     * Creates a store for an edition that keeps its checkpoints in the process.
     *
     * @return a disabled store that keeps its checkpoints in the process
     */
    public static EnterpriseCheckpointStore disabled() {
        return new EnterpriseCheckpointStore(null);
    }

    /**
     * Opens the checkpoint pool over the gateway database.
     *
     * @param settings connection settings of the database
     * @param maxConnections connections held at once, at least one
     * @return the store
     */
    public static EnterpriseCheckpointStore open(GatewayDbSettings settings, int maxConnections) {
        return new EnterpriseCheckpointStore(new GatewayDataSource(settings,
                Math.max(1, maxConnections)));
    }

    /**
     * Wraps a data source that is already open. The deployment opens the pool itself with {@link #open}; this
     * seam serves an embedded database, in a test for example.
     *
     * @param dataSource the open data source; the store closes it
     * @return the store
     */
    public static EnterpriseCheckpointStore of(GatewayDataSource dataSource) {
        return new EnterpriseCheckpointStore(java.util.Objects.requireNonNull(dataSource, "dataSource"));
    }

    /**
     * Reports whether this edition shares its checkpoints through the gateway database.
     *
     * @return {@code true} when the store writes through the gateway database
     */
    public boolean isEnabled() {
        return kvStore != null;
    }

    /**
     * Returns the checkpointer type token that selects this store.
     *
     * @return the checkpointer type token
     */
    public String type() {
        return TYPE;
    }

    /**
     * Returns the key-value store the checkpointer writes through.
     *
     * @return the key-value store, or {@code null} when the store is disabled
     */
    public BaseKVStore kvStore() {
        return kvStore;
    }

    /**
     * Builds the Agent Core checkpointer configuration that writes through this store.
     *
     * @return the checkpointer configuration map
     */
    public Map<String, Object> toCheckpointerConfig() {
        return Map.of("type", PERSISTENCE_TYPE, "conf", Map.of(KV_STORE_KEY, kvStore));
    }

    @Override
    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }
}
