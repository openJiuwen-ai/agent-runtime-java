/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import javax.sql.DataSource;

/**
 * A JDBC {@link DataSource} over the gateway database that hands out pooled connections.
 *
 * <p>Agent Core stores checkpoints through a {@code DataSource}, one connection per operation. This class adapts
 * the {@link GatewayConnectionPool} the gateway store already uses: {@code Connection.close()} hands the connection
 * back instead of closing it, so a checkpoint write costs no connection set-up.</p>
 *
 * @since 2026-12-25
 */
public final class GatewayDataSource implements DataSource, AutoCloseable {
    private final GatewayConnectionPool pool;

    /**
     * Opens the pool.
     *
     * @param settings connection settings of the database
     * @param maxConnections connections held at once
     */
    public GatewayDataSource(GatewayDbSettings settings, int maxConnections) {
        this(new GatewayConnectionPool(settings, maxConnections));
    }

    GatewayDataSource(GatewayConnectionPool pool) {
        this.pool = java.util.Objects.requireNonNull(pool, "pool");
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection raw = pool.borrow();
        AtomicBoolean returned = new AtomicBoolean();
        Object proxyInstance = Proxy.newProxyInstance(GatewayDataSource.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "close":
                            // The pool hands the connection out again; closing it would cost the next borrower a
                            // connection set-up. A second close is ignored so the pool never counts one connection
                            // twice.
                            if (returned.compareAndSet(false, true)) {
                                pool.release(raw);
                            }
                            return null;
                        case "isClosed":
                            return false;
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "toString":
                            return "GatewayDataSource pooled connection";
                        default:
                            try {
                                return method.invoke(raw, args);
                            } catch (InvocationTargetException error) {
                                throw error.getCause();
                            }
                    }
                });
        if (proxyInstance instanceof Connection connection) {
            return connection;
        }
        throw new IllegalStateException("the pooled connection proxy is not a Connection");
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new SQLException("the gateway data source takes its credentials from the gateway settings");
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("the gateway data source has no login timeout setting");
    }

    @Override
    public int getLoginTimeout() {
        return 0;
    }

    @Override
    public Logger getParentLogger() {
        return Logger.getLogger("com.openjiuwen.service.gateway");
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("the gateway data source is not a wrapper for " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }

    /**
     * Closes the pool; connections still in use are closed by their holders.
     */
    @Override
    public void close() {
        pool.close();
    }
}
