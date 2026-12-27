/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A small bounded pool of JDBC connections to the gateway main database (design D1, connection question Q19).
 *
 * <p>The pool opens a connection on demand, hands it out to one borrower at a time and returns it to the pool
 * on release. A borrowed connection is validated before use; a dead one is replaced. Borrowers beyond the
 * capacity fail after a bounded wait instead of queueing forever, because the callers run on request threads.
 *
 * <p>Uses {@link DriverManager} directly: the drivers register themselves from their service declarations, so
 * no connection-pool library is added to the repository.
 *
 * @since 2026-12-22
 */
public final class GatewayConnectionPool implements AutoCloseable {
    /** Default number of connections held at once. */
    public static final int DEFAULT_MAX_CONNECTIONS = 4;

    /** How long a borrower waits for a released connection before failing. */
    static final Duration DEFAULT_BORROW_TIMEOUT = Duration.ofSeconds(10);

    /** How long a validation probe may take. */
    static final int VALIDATION_TIMEOUT_SECONDS = 2;

    private final ConnectionOpener opener;
    private final int maxConnections;
    private final Duration borrowTimeout;
    private final Semaphore permits;
    private final LinkedBlockingQueue<Connection> idle = new LinkedBlockingQueue<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Creates a pool with the default capacity and borrow timeout over the settings' JDBC URL.
     *
     * @param settings the settings whose JDBC URL, capacity and timeout configure the pool
     */
    public GatewayConnectionPool(GatewayDbSettings settings) {
        this(openerOf(settings), DEFAULT_MAX_CONNECTIONS, DEFAULT_BORROW_TIMEOUT);
    }

    public GatewayConnectionPool(GatewayDbSettings settings, int maxConnections) {
        this(openerOf(settings), maxConnections, DEFAULT_BORROW_TIMEOUT);
    }

    GatewayConnectionPool(ConnectionOpener opener, int maxConnections, Duration borrowTimeout) {
        this.opener = Objects.requireNonNull(opener, "opener is required");
        if (maxConnections < 1) {
            throw new IllegalArgumentException("maxConnections must be at least 1");
        }
        this.maxConnections = maxConnections;
        this.borrowTimeout = Objects.requireNonNull(borrowTimeout, "borrowTimeout is required");
        this.permits = new Semaphore(maxConnections);
    }

    /** Opens one raw connection; the seam the tests drive with an in-memory database. */
    interface ConnectionOpener {
        /**
         * Opens one raw connection to the database.
         *
         * @return the connection, ready for the pool to manage
         * @throws SQLException when the database cannot be reached
         */
        Connection open() throws SQLException;
    }

    private static ConnectionOpener openerOf(GatewayDbSettings settings) {
        Objects.requireNonNull(settings, "settings is required");
        return () -> {
            try {
                Connection connection = DriverManager.getConnection(settings.jdbcUrl(), settings.user(),
                        settings.password());
                if (settings.isSqlite()) {
                    configureSqlite(connection);
                }
                return connection;
            } catch (SQLException error) {
                throw new SQLException("gateway database connection failed: " + settings.jdbcUrl(), error);
            }
        };
    }

    /**
     * SQLite readers share the gateway's file with Python and other pods: bounded lock waits, no long writes.
     *
     * @param connection the connection to configure
     * @throws SQLException when a statement cannot be executed on the connection
     */
    private static void configureSqlite(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA synchronous=NORMAL");
            try (ResultSet result = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                if (result.next() && !"wal".equalsIgnoreCase(result.getString(1))) {
                    throw new SQLException("gateway SQLite database could not enable WAL");
                }
            }
        }
    }

    /**
     * Borrows one validated connection. The caller must hand it back with {@link #release(Connection)} in a
     * {@code finally} block, exactly once.
     *
     * @return a live connection
     * @throws SQLException when no connection could be opened or borrowed in time
     * @throws IllegalStateException when the pool is closed
     */
    public Connection borrow() throws SQLException {
        if (closed.get()) {
            throw new IllegalStateException("gateway connection pool is closed");
        }
        boolean isAcquired;
        try {
            isAcquired = permits.tryAcquire(borrowTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted while waiting for a gateway connection", interrupted);
        }
        if (!isAcquired) {
            throw new SQLException("gateway connection pool exhausted (max " + maxConnections + ")");
        }
        try {
            Connection connection = idle.poll();
            if (connection == null) {
                connection = opener.open();
            }
            if (!connection.isValid(VALIDATION_TIMEOUT_SECONDS)) {
                closeQuietly(connection);
                connection = opener.open();
            }
            return connection;
        } catch (SQLException | RuntimeException failure) {
            permits.release();
            throw failure;
        }
    }

    /**
     * Returns a borrowed connection to the pool, or closes it when the pool is gone.
     *
     * @param connection the connection to return, {@code null} is ignored
     */
    public void release(Connection connection) {
        if (connection == null) {
            return;
        }
        permits.release();
        if (closed.get() || !idle.offer(connection)) {
            closeQuietly(connection);
        }
    }

    /**
     * Closes the idle connections; connections still in use are closed by their holders.
     */
    @Override
    public void close() {
        closed.set(true);
        Connection connection;
        while ((connection = idle.poll()) != null) {
            closeQuietly(connection);
        }
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException | RuntimeException ignored) {
            // The pool is discarding the connection; a failed close must not mask the caller's error.
        }
    }
}
