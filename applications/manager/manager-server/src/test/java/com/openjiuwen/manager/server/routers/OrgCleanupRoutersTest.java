/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Port of tests/unit_tests/manager/test_org_cleanup.py.
 *
 * <p>Python patches {@code gateway_request} and {@code _user_org_groups}; here the gateway client is a Mockito
 * mock and the identity directory is a local JDK {@link HttpServer} on the loopback interface, so
 * {@code _user_org_groups} is exercised through the controller.
 *
 * @since 2026-12-18
 */
class OrgCleanupRoutersTest {
    private final Client client = mock(Client.class);

    private HttpServer identity;

    private OrgCleanupRouters controller;

    @AfterEach
    void tearDown() {
        if (controller != null) {
            controller.shutdown();
        }
        if (identity != null) {
            identity.stop(0);
        }
    }

    private static DbHandler handler(String... clusterIds) {
        DbHandler handler = mock(DbHandler.class);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String cid : clusterIds) {
            Map<String, Object> row = new HashMap<>();
            row.put("cluster_id", cid);
            rows.add(row);
        }
        when(handler.listRecords(eq("instance_info"), anyMap(), eq(1000), eq(0))).thenReturn(rows);
        return handler;
    }

    private OrgCleanupRouters controller(DbHandler handler, String identityBase) {
        Map<String, String> env = new HashMap<>();
        env.put("IDENTITY_PUBLIC_KEY_URL", identityBase + "/v1/auth/public_key/");
        Settings settings = new Settings(env::get);
        controller = new OrgCleanupRouters(mock(AuthGuards.class), handler, settings, client, new ObjectMapper());
        return controller;
    }

    /** Starts a fake identity service answering {@code GET /v1/users/{id}/orgs} with a fixed status and body. */
    private String identityServer(int status, String body, AtomicReference<String> seenPath,
            AtomicReference<String> seenAuth) throws IOException {
        identity = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        identity.createContext("/", exchange -> {
            seenPath.set(exchange.getRequestURI().getRawPath());
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        identity.start();
        return "http://127.0.0.1:" + identity.getAddress().getPort();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(ResponseModel<Object> response) {
        return (Map<String, Object>) response.data();
    }

    @Test
    void reclaimOrgTeams_oneClusterOffline_reportsPerClusterResults() {
        // Given two clusters, the second gateway call fails
        when(client.gatewayRequest(eq("cluster_02"), anyString(), anyString(), anyMap(), anyDouble()))
                .thenThrow(new IllegalArgumentException("offline"));

        // When
        ResponseModel<Object> response = controller(handler("cluster_01", " ", "cluster_02"), "http://x")
                .reclaimOrgTeams("grp2");

        // Then
        assertThat(response.code()).isEqualTo(200);
        assertThat(response.message()).isEqualTo("success");
        assertThat(data(response).get("group_id")).isEqualTo("grp2");
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("cluster_id", "cluster_01");
        ok.put("ok", true);
        Map<String, Object> failed = new LinkedHashMap<>();
        failed.put("cluster_id", "cluster_02");
        failed.put("ok", false);
        failed.put("error", "offline");
        assertThat(data(response).get("clusters")).isEqualTo(List.of(ok, failed));
        verify(client).gatewayRequest("cluster_01", "POST", "/api/v1/team-quota/orgs/grp2/stop", Map.of(), 60.0);
    }

    @Test
    void reclaimOrgTeams_blankGroupId_throws400() {
        // Given / When / Then
        assertThatThrownBy(() -> controller(handler(), "http://x").reclaimOrgTeams(" "))
                .isInstanceOfSatisfying(ResponseStatusException.class, exc -> {
                    assertThat(exc.getStatusCode().value()).isEqualTo(400);
                    assertThat(exc.getReason()).isEqualTo("group_id is required");
                });
    }

    @Test
    void reclaimOrgTeams_specialCharacters_quotesPathSegment() {
        // Given a group id that needs percent-encoding
        // When
        controller(handler("c1"), "http://x").reclaimOrgTeams(" a/b c\u00e9 ");

        // Then urllib.parse.quote(gid, safe='') encoding
        verify(client).gatewayRequest("c1", "POST", "/api/v1/team-quota/orgs/a%2Fb%20c%C3%A9/stop", Map.of(),
                60.0);
    }

    @Test
    void reclaimOrgTeams_everyClusterFails_throws503() {
        // Given every gateway call fails
        when(client.gatewayRequest(anyString(), anyString(), anyString(), anyMap(), anyDouble()))
                .thenThrow(new IllegalStateException("offline"));
        OrgCleanupRouters routers = controller(handler("cluster_01", "cluster_02"), "http://x");

        // When / Then
        assertThatThrownBy(() -> routers.reclaimOrgTeams("grp2"))
                .isInstanceOfSatisfying(ResponseStatusException.class, exc -> {
                    assertThat(exc.getStatusCode().value()).isEqualTo(503);
                    assertThat(exc.getReason()).isEqualTo("team reclaim failed on every cluster");
                });
        verify(client, times(2)).gatewayRequest(anyString(), anyString(), anyString(), anyMap(), anyDouble());
    }

    @Test
    void reclaimOrgTeams_noClusters_returnsEmptyList() {
        // Given no instances
        // When
        ResponseModel<Object> response = controller(handler(), "http://x").reclaimOrgTeams("g1");

        // Then an empty fan-out is not an error
        assertThat(data(response).get("clusters")).isEqualTo(List.of());
    }

    @Test
    void reclaimUserTeams_currentOrgs_passesKeepGroupIds() throws IOException {
        // Given the identity service lists the user's groups (blank entries dropped)
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        String base = identityServer(200, "{\"group_ids\": [\"grp1\", \" \", \"g2\"]}", path, auth);

        // When
        ResponseModel<Object> response = controller(handler("cluster_01"), base)
                .reclaimUserTeams("u2", " Bearer token ");

        // Then
        assertThat(data(response).get("user_id")).isEqualTo("u2");
        assertThat(data(response).get("keep_group_ids")).isEqualTo(List.of("grp1", "g2"));
        assertThat(path.get()).isEqualTo("/v1/users/u2/orgs");
        assertThat(auth.get()).isEqualTo("Bearer token");
        verify(client).gatewayRequest("cluster_01", "POST", "/api/v1/team-quota/users/u2/stop",
                Map.of("keep_group_ids", List.of("grp1", "g2")), 60.0);
    }

    @Test
    void reclaimUserTeams_userDeleted_stopsAllTeams() throws IOException {
        // Given the identity service answers 404 for the user
        String base = identityServer(404, "", new AtomicReference<>(), new AtomicReference<>());

        // When
        ResponseModel<Object> response = controller(handler("cluster_01"), base).reclaimUserTeams("u2", "Bearer t");

        // Then
        assertThat(data(response).get("keep_group_ids")).isEqualTo(List.of());
        verify(client).gatewayRequest("cluster_01", "POST", "/api/v1/team-quota/users/u2/stop",
                Map.of("keep_group_ids", List.of()), 60.0);
    }

    @Test
    void reclaimUserTeams_unreadableBody_throws503WithoutFanOut() throws IOException {
        // Given the identity service returns a non-JSON body
        String base = identityServer(200, "not json", new AtomicReference<>(), new AtomicReference<>());

        // When / Then
        OrgCleanupRouters routers = controller(handler("cluster_01"), base);
        assertThatThrownBy(() -> routers.reclaimUserTeams("u2", "Bearer t"))
                .isInstanceOfSatisfying(ResponseStatusException.class, exc -> {
                    assertThat(exc.getStatusCode().value()).isEqualTo(503);
                    assertThat(exc.getReason()).isEqualTo("identity directory unavailable");
                });
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any(), anyDouble());
    }

    @Test
    void reclaimUserTeams_identityErrorOrMissingToken_throws503() throws IOException {
        // Given an identity service answering 500, or a missing token, or a body without a list
        String failing = identityServer(500, "{}", new AtomicReference<>(), new AtomicReference<>());
        OrgCleanupRouters routers = controller(handler("cluster_01"), failing);

        // When / Then
        assertThatThrownBy(() -> routers.reclaimUserTeams("u2", "Bearer t"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> routers.reclaimUserTeams("u2", "  "))
                .isInstanceOf(ResponseStatusException.class);
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any(), anyDouble());
    }

    @Test
    void reclaimUserTeams_groupIdsNotAList_throws503() throws IOException {
        // Given a JSON object without a group_ids list
        String base = identityServer(200, "{\"group_ids\": \"g1\"}", new AtomicReference<>(),
                new AtomicReference<>());

        // When / Then
        OrgCleanupRouters routers = controller(handler("cluster_01"), base);
        assertThatThrownBy(() -> routers.reclaimUserTeams("u2", "Bearer t"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    exc -> assertThat(exc.getStatusCode().value()).isEqualTo(503));
    }

    @Test
    void reclaimUserTeams_blankUserId_throws400() {
        // Given / When / Then
        assertThatThrownBy(() -> controller(handler(), "http://x").reclaimUserTeams(" ", "Bearer t"))
                .isInstanceOfSatisfying(ResponseStatusException.class, exc -> {
                    assertThat(exc.getStatusCode().value()).isEqualTo(400);
                    assertThat(exc.getReason()).isEqualTo("user_id is required");
                });
    }
}
