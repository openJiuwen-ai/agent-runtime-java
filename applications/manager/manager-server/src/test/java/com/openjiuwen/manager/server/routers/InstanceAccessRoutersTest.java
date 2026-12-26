/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.core.authz.IdentityReferenceCount;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.infrastructure.ClusterId;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests of manager_server/routers/instance_access_routers.py ported to {@link InstanceAccessRouters}.
 *
 * <p>Standalone MockMvc with the real {@link AuthGuards} (mocked JWT decoding, see
 * {@link AuthzRoutersTest#fakeJwt()}), a mocked {@link ClusterId} that knows instance {@code c1}, and a SQLite temp
 * database. Covers the admin guard (legacy routes of tests/unit_tests/test_management_authentication.py), the
 * grant CRUD and the reverse lookups / identity reference counts.
 *
 * @since 2026-12-18
 */
class InstanceAccessRoutersTest {
    private static final String ADMIN = "Bearer manager:admin";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("access.db").toString());
        handler.initDatabase();
        handler.connect();
        List<TableDefinition> defs = new ArrayList<>(AuthzModels.AUTHZ_TABLE_DEFINITIONS);
        defs.add(InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF);
        defs.add(InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF);
        defs.add(InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF);
        defs.add(QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF);
        defs.add(QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF);
        for (TableDefinition def : defs) {
            handler.initTable(def);
        }
        new Service().seedAuthzDefaults(handler);

        ClusterId clusterIds = mock(ClusterId.class);
        when(clusterIds.validateClusterId(any(DbHandler.class), anyString())).thenAnswer(invocation -> {
            String raw = ((String) invocation.getArgument(1)).strip();
            if (!"c1".equals(raw)) {
                throw new IllegalArgumentException("unknown cluster_id='" + raw + "'");
            }
            return raw;
        });
        AuthGuards guards = new AuthGuards(AuthzRoutersTest.fakeJwt(), handler);
        mvc = MockMvcBuilders.standaloneSetup(
                new InstanceAccessRouters(guards, handler, clusterIds, new IdentityReferenceCount()))
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(AuthzRoutersTest.snakeCaseMapper()))
                .build();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    @Test
    void anyRoute_nonAdminOrWrongSurface_returns401Or403() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/instances/c1/users"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/instances/c1/users").header("Authorization", "Bearer manager:regular"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("admin required"));
        mvc.perform(get("/api/v1/user-gateways").header("Authorization", "Bearer user:admin"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("manager session required"));
        mvc.perform(post("/api/v1/instances/c1/users").header("Authorization", "Bearer manager:regular")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownInstance_grantRoutes_return404WithValueErrorText() throws Exception {
        // Given / When / Then
        mvc.perform(get("/api/v1/instances/nope/orgs").header("Authorization", ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("unknown cluster_id='nope'"));
        mvc.perform(post("/api/v1/instances/nope/users").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"u1\"]}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void userGrants_bindListUpdateUnbind_matchPythonPayloads() throws Exception {
        // Given / When: bind two users, one twice
        mvc.perform(post("/api/v1/instances/c1/users").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"u1\", \"u2\", \"u1\", \" \"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.added.length()").value(2))
                .andExpect(jsonPath("$.data.skipped[0]").value("u1"));

        // Then: list carries items and user_ids; granted_by is the admin
        mvc.perform(get("/api/v1/instances/c1/users").header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user_ids.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].granted_by").value("admin"))
                .andExpect(jsonPath("$.data.items[0].login_policy").value("allow"))
                .andExpect(jsonPath("$.data.items[0].enabled").value(true))
                .andExpect(jsonPath("$.data.items[0].expires_at").isEmpty());

        // When: patch u1 to deny with an expiry
        mvc.perform(patch("/api/v1/instances/c1/users/u1").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"login_policy\": \"deny\", \"expires_at\": \"2999-01-01T00:00:00Z\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.login_policy").value("deny"))
                .andExpect(jsonPath("$.data.expires_at").value("2999-01-01T00:00:00Z"));
        mvc.perform(patch("/api/v1/instances/c1/users/ghost").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\": false}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("instance grant not found"));

        // When: unbind
        mvc.perform(delete("/api/v1/instances/c1/users").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"u1\", \"ghost\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed.length()").value(1))
                .andExpect(jsonPath("$.data.removed[0]").value("u1"));
    }

    @Test
    void orgGrants_bindAndReverseLookup_returnBindingsPerId() throws Exception {
        // Given an org grant and a disabled one on c1
        mvc.perform(post("/api/v1/instances/c1/orgs").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"g1\"]}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/instances/c1/orgs").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"g2\"], \"enabled\": false}"))
                .andExpect(status().isOk());

        // When / Then
        mvc.perform(get("/api/v1/instances/c1/orgs").header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.group_ids.length()").value(2));
        mvc.perform(get("/api/v1/org-gateways").param("group_ids", "g1, g2,,g3")
                .header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bindings.g1[0]").value("c1"))
                .andExpect(jsonPath("$.data.bindings.g2").isEmpty())
                .andExpect(jsonPath("$.data.bindings.g3").isEmpty());
        mvc.perform(get("/api/v1/user-gateways").header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bindings").isEmpty());
    }

    @Test
    void bind_invalidBody_returns422() throws Exception {
        // Given / When / Then: Literal login_policy and min_length ids
        mvc.perform(post("/api/v1/instances/c1/orgs").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"g1\"], \"login_policy\": \"maybe\"}"))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(delete("/api/v1/instances/c1/orgs").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": []}"))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void references_grantsAndMatchExpr_countedPerIdentity() throws Exception {
        // Given an org grant on c1
        mvc.perform(post("/api/v1/instances/c1/orgs").header("Authorization", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\": [\"swarm\"]}"))
                .andExpect(status().isOk());

        // When / Then
        mvc.perform(get("/api/v1/org-references/swarm").header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.group_id").value("swarm"))
                .andExpect(jsonPath("$.data.instance_grants").value(1))
                .andExpect(jsonPath("$.data.total").value(1));
        mvc.perform(get("/api/v1/user-references/alice").header("Authorization", ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user_id").value("alice"))
                .andExpect(jsonPath("$.data.total").value(0));
        mvc.perform(get(java.net.URI.create("/api/v1/user-references/%20")).header("Authorization", ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("user_id is required"));
    }
}
