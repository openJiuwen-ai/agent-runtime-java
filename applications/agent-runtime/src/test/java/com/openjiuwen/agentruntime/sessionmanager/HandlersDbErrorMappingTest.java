/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import com.openjiuwen.agentruntime.Errors;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.Main;
import com.openjiuwen.runtime.service.Envelope;
import com.openjiuwen.runtime.service.ResponseEnvelope;

/**
 * Python session_manager/handlers.py {@code _INFRA_EXCEPTIONS}: every SQLAlchemy {@code OperationalError} (for
 * SQLite also schema errors such as "no such table") and {@code InterfaceError} is 503 STATE_UNAVAILABLE; Spring's
 * equivalents are mapped the same way.
 */
class HandlersDbErrorMappingTest {

    @BeforeAll
    static void registerCodes() {
        Errors.registerCodes();
    }

    @Test
    void isInfraFailure_connectionLockAndTimeout_true() {
        // Given / When / Then
        assertThat(Handlers.isInfraFailure(new CannotGetJdbcConnectionException("pool exhausted"))).isTrue();
        assertThat(Handlers.isInfraFailure(new CannotAcquireLockException("database is locked"))).isTrue();
        assertThat(Handlers.isInfraFailure(new QueryTimeoutException("statement timeout"))).isTrue();
    }

    @Test
    void isInfraFailure_sqliteOperationalCodes_trueEvenWhenUncategorizedOrGrammar() {
        // Given: xerial gives SQLITE_ERROR without SQLState, Spring cannot categorise it
        SQLiteException noSuchTable = new SQLiteException("no such table: x", SQLiteErrorCode.SQLITE_ERROR);
        SQLiteException busy = new SQLiteException("database is locked", SQLiteErrorCode.SQLITE_BUSY);
        SQLiteException ioErr = new SQLiteException("disk I/O error", SQLiteErrorCode.SQLITE_IOERR_WRITE);
        // When / Then
        assertThat(Handlers.isInfraFailure(new UncategorizedSQLException("q", "select", noSuchTable))).isTrue();
        assertThat(Handlers.isInfraFailure(new BadSqlGrammarException("q", "select", noSuchTable))).isTrue();
        assertThat(Handlers.isInfraFailure(new UncategorizedSQLException("q", "select", busy))).isTrue();
        assertThat(Handlers.isInfraFailure(new UncategorizedSQLException("q", "insert", ioErr))).isTrue();
    }

    @Test
    void isInfraFailure_integrityOrServerGrammarError_false() {
        // Given: sqlite3 IntegrityError and PostgreSQL ProgrammingError are 500 in Python
        SQLiteException constraint = new SQLiteException("UNIQUE constraint failed",
            SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE);
        SQLException pgUndefinedTable = new SQLException("relation \"x\" does not exist", "42P01");
        // When / Then
        assertThat(Handlers.isInfraFailure(new DataIntegrityViolationException("dup", constraint))).isFalse();
        assertThat(Handlers.isInfraFailure(new BadSqlGrammarException("q", "select", pgUndefinedTable))).isFalse();
        assertThat(Handlers.isInfraFailure(new UncategorizedSQLException("q", "select",
            new SQLException("other")))).isFalse();
    }

    @Test
    void pythonInfraName_sqliteMisuse_interfaceErrorOtherwiseOperationalError() {
        // Given
        SQLiteException misuse = new SQLiteException("bad parameter", SQLiteErrorCode.SQLITE_RANGE);
        SQLiteException error = new SQLiteException("no such table: x", SQLiteErrorCode.SQLITE_ERROR);
        // When / Then
        assertThat(Handlers.pythonInfraName(new UncategorizedSQLException("q", "s", misuse)))
            .isEqualTo("InterfaceError");
        assertThat(Handlers.pythonInfraName(new UncategorizedSQLException("q", "s", error)))
            .isEqualTo("OperationalError");
        assertThat(Handlers.isInfraFailure(new UncategorizedSQLException("q", "s", misuse))).isTrue();
    }

    @Test
    void handleConfigSync_sqliteTableMissing_returns503OperationalError() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: the config tables vanished from the real SQLite database
            for (String table : List.of(ConfigStoreModule.TEMPLATE_TABLE, ConfigStoreModule.ROUTING_SCOPE_TABLE,
                ConfigStoreModule.CONTAINER_TABLE)) {
                rt.db.getJdbcTemplate().execute("DROP TABLE IF EXISTS " + table);
            }
            Handlers h = handlers(rt);
            Map<String, Object> template = new LinkedHashMap<>();
            template.put("template_id", "tpl-x");
            template.put("agent_image", "agentserver:1.0");
            template.put("namespace", "default");
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("scope_id", "scope-x");
            scope.put("index", 0);
            scope.put("template_id", "tpl-x");
            scope.put("routing_rules", "");
            Map<String, Object> payload = SplitSyncPayload.of(List.of(template), List.of(scope));
            // When
            Object resp = h.handleConfigSync(envelope("config_sync", payload));
            // Then
            assertThat(resp).isInstanceOf(ResponseEnvelope.class);
            ResponseEnvelope env = (ResponseEnvelope) resp;
            assertThat(env.ok()).isFalse();
            assertThat(env.errorCode()).isEqualTo("STATE_UNAVAILABLE");
            assertThat(env.retryAfter()).isEqualTo(1);
            assertThat(env.errorMessage()).startsWith("state backend unavailable: OperationalError: ")
                .contains("no such table");
        }
    }

    @SuppressWarnings("unchecked")
    private static Handlers handlers(SmRuntimeFixture rt) {
        ObjectProvider<LinkMTLSConfig> noLink = mock(ObjectProvider.class);
        Main.RequestPipeline pipeline = new Main.RequestPipeline((id, env, next) -> next.get(), "inst-test");
        return new Handlers(rt.orchestrator, rt.configStore, rt.rmFacade, mock(MemoryKeys.class), noLink,
            rt.smState, pipeline);
    }

    private static Envelope<Map<String, Object>> envelope(String type, Map<String, Object> rawdata) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", "req-" + UUID.randomUUID().toString().substring(0, 8));
        metadata.put("session_id", "sess-db");
        metadata.put("user_id", "u");
        metadata.put("bot_id", "b");
        metadata.put("extra", new LinkedHashMap<>(Map.of("group_id", "g")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("metadata", metadata);
        body.put("rawdata", rawdata);
        return Envelope.fromDict(body);
    }
}
