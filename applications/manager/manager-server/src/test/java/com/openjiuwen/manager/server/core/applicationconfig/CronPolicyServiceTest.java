/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.ack;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.ackingClient;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.fixedClock;
import static com.openjiuwen.manager.server.core.applicationconfig.AppConfigTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Port of the {@code push_cron_policy_sync_to_gateway} cases of
 * tests/unit_tests/manager/test_sync_data_to_gateway_app_configs.py, plus the {@code _require_limit} and CRUD logic
 * of manager_server/core/application_config/cron_policy.py.
 *
 * @since 2026-12-18
 */
class CronPolicyServiceTest {
    private static final String TABLE = "cron_policy";
    private static final String LIMIT_ERROR = "max_jobs_per_user must be an integer >= 0";

    @Test
    void pushSync_storedRow_putsManagerRow() {
        // Given a stored policy
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.of(row("max_jobs_per_user", 8)));
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack());

        // When
        Map<String, Object> result = new CronPolicy(client).pushCronPolicySyncToGateway(handler, "jid-1");

        // Then
        assertThat(result.get("success_flag")).isEqualTo(true);
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/cron-policy", Map.of("max_jobs_per_user", 8L));
    }

    @Test
    void pushSync_missingRow_skipsGateway() {
        // Given no stored policy
        DbHandler handler = mock(DbHandler.class);
        Client client = mock(Client.class);
        when(handler.get(eq(TABLE), any())).thenReturn(Optional.empty());

        // When
        Map<String, Object> result = new CronPolicy(client).pushCronPolicySyncToGateway(handler, "jid-1");

        // Then
        verifyNoInteractions(client);
        assertThat(((Map<?, ?>) result.get("result")).get("synced")).isEqualTo(false);
    }

    @Test
    void requireLimit_pythonIntCoercion_acceptsIntsStringsAndFloats() {
        // Given / When / Then: int(raw) semantics, None/bool/negative rejected
        assertThat(CronPolicy.requireLimit(5)).isEqualTo(5L);
        assertThat(CronPolicy.requireLimit(" 7 ")).isEqualTo(7L);
        assertThat(CronPolicy.requireLimit(3.9d)).isEqualTo(3L);
        assertThatThrownBy(() -> CronPolicy.requireLimit(null)).hasMessage(LIMIT_ERROR);
        assertThatThrownBy(() -> CronPolicy.requireLimit(true)).hasMessage(LIMIT_ERROR);
        assertThatThrownBy(() -> CronPolicy.requireLimit(-1)).hasMessage(LIMIT_ERROR);
        assertThatThrownBy(() -> CronPolicy.requireLimit("abc")).hasMessage(LIMIT_ERROR);
    }

    @Test
    void upsert_sqliteCreateUpdateDelete_roundTrips(@TempDir Path dir) {
        // Given a SQLite database
        DbHandler handler = AppConfigTestSupport.sqlite(dir);
        Client client = ackingClient();
        CronPolicyService svc = new CronPolicyService(handler, client, fixedClock());

        // When
        svc.upsert("jid-1", 5);
        Map<String, Object> updated = svc.upsert("jid-1", 0);

        // Then
        assertThat(updated.get("max_jobs_per_user")).isEqualTo(0L);
        assertThat(updated.get("updated_at")).isEqualTo("2026-12-18T10:00:00.123456Z");
        verify(client).gatewayRequest("jid-1", "PUT", "/api/v1/cron-policy", Map.of("max_jobs_per_user", 0L));
        svc.delete("jid-1");
        verify(client).gatewayRequest("jid-1", "DELETE", "/api/v1/cron-policy", Map.of());
        assertThat(svc.get("jid-1")).isEmpty();
        assertThatThrownBy(() -> svc.delete("jid-1")).hasMessage("cron policy not found");
    }
}
