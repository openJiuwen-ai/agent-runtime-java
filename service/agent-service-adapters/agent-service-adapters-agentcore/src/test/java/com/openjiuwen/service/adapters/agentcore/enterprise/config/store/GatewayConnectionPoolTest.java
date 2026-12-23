/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

/**
 * Exercises the small connection pool against an in-memory H2 database: connections are validated, returned
 * and closed in the order the design promises (design D1, question Q19).
 */
class GatewayConnectionPoolTest {

    private static final String URL = "jdbc:h2:mem:gateway-pool-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(300);

    @Test
    void aBorrowedConnectionIsLiveAndReleasingReturnsItToThePool() throws SQLException {
        GatewayConnectionPool pool = new GatewayConnectionPool(opener(), 2, SHORT_TIMEOUT);
        try {
            Connection connection = pool.borrow();
            assertThat(connection.isValid(2)).isTrue();
            pool.release(connection);

            Connection again = pool.borrow();
            // The released connection is reused instead of opened again.
            assertThat(again).isSameAs(connection);
            pool.release(again);
        } finally {
            pool.close();
        }
    }

    @Test
    void aBorrowerBeyondTheCapacityFailsInsteadOfWaitingForever() throws SQLException {
        GatewayConnectionPool pool = new GatewayConnectionPool(opener(), 1, SHORT_TIMEOUT);
        try {
            Connection first = pool.borrow();
            assertThatThrownBy(pool::borrow).isInstanceOf(SQLException.class)
                    .hasMessageContaining("gateway connection pool exhausted");
            pool.release(first);
        } finally {
            pool.close();
        }
    }

    @Test
    void aReleasedConnectionIsUsableForQueries() throws SQLException {
        GatewayConnectionPool pool = new GatewayConnectionPool(opener(), 2, SHORT_TIMEOUT);
        try {
            Connection connection = pool.borrow();
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE probe (id INT PRIMARY KEY)");
                statement.execute("INSERT INTO probe VALUES (1)");
            }
            pool.release(connection);

            Connection reused = pool.borrow();
            try (Statement statement = reused.createStatement();
                    ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM probe")) {
                resultSet.next();
                assertThat(resultSet.getInt(1)).isEqualTo(1);
            }
            pool.release(reused);
        } finally {
            pool.close();
        }
    }

    @Test
    void closingThePoolClosesTheIdleConnectionsAndRefusesFurtherBorrows() throws SQLException {
        GatewayConnectionPool pool = new GatewayConnectionPool(opener(), 2, SHORT_TIMEOUT);
        Connection connection = pool.borrow();
        pool.release(connection);
        pool.close();

        assertThatThrownBy(pool::borrow).isInstanceOf(IllegalStateException.class);
        assertThat(connection.isClosed()).isTrue();
    }

    @Test
    void aConnectionTheOpenerCannotOpenFailsTheBorrow() {
        GatewayConnectionPool pool = new GatewayConnectionPool(() -> {
            throw new SQLException("unreachable gateway");
        }, 2, SHORT_TIMEOUT);
        try {
            assertThatThrownBy(pool::borrow).isInstanceOf(SQLException.class).hasMessageContaining("unreachable");
        } finally {
            pool.close();
        }
    }

    private static GatewayConnectionPool.ConnectionOpener opener() {
        return () -> java.sql.DriverManager.getConnection(URL, "sa", "");
    }
}
