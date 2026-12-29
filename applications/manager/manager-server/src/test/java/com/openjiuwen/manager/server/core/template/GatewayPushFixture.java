/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test fixture for the Gateway push tests: a temporary SQLite manager database with every manager table (Python
 * {@code manager_api.handler}) and a recording stand-in for {@code gateway_request} (Python {@code gateway_sim}).
 *
 * @since 2026-12-18
 */
final class GatewayPushFixture {
    /** Fixed clock of the tests. */
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    private GatewayPushFixture() {
    }

    /**
     * One recorded {@code gateway_request(cluster_id, method, path, payload)} call (Python {@code gateway_sim.calls}).
     *
     * @param clusterId target Gateway
     * @param method HTTP method
     * @param path request path
     * @param payload JSON body
     */
    record Call(String clusterId, String method, String path, Map<String, Object> payload) {
    }

    /**
     * Opens a connected SQLite handler on {@code dir/manager.db} with all manager tables created.
     *
     * @param dir temporary directory
     * @return connected handler
     */
    static DbHandler open(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("manager.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition def : TableInit.ALL_TABLE_DEFINITIONS) {
            handler.initTable(def);
        }
        return handler;
    }

    /**
     * Object mapper configured like the application (snake_case, ISO dates).
     *
     * @return mapper
     */
    static ObjectMapper mapper() {
        return new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * A {@link Client} mock whose {@code gatewayRequest} records every call and answers like the Gateway simulator.
     *
     * @param calls sink of the recorded calls
     * @return client mock
     */
    @SuppressWarnings("unchecked")
    static Client recordingClient(List<Call> calls) {
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), anyMap())).thenAnswer(invocation -> {
            calls.add(new Call(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2),
                    new LinkedHashMap<>((Map<String, Object>) invocation.getArgument(3))));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success_flag", true);
            out.put("result", Map.of("result", "ok"));
            out.put("transport", "http");
            return out;
        });
        return client;
    }

    /**
     * An {@link Endpoint} mock that reports the given Gateways as reachable.
     *
     * @param reachable reachable cluster ids
     * @return endpoint mock
     */
    static Endpoint reachableEndpoint(Collection<String> reachable) {
        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.listReachableClusterIds(any())).thenReturn(new ArrayList<>(reachable));
        return endpoint;
    }

    /**
     * Inserts an {@code agent_template} row.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param templateRef template_ref JSON, may be null
     * @param data data JSON, may be null
     */
    static void insertAgentTemplate(DbHandler handler, String templateId, Object templateRef, Object data) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", "Agent " + templateId);
        row.put("template_ref", templateRef);
        row.put("enabled", true);
        row.put("data", data);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(), row);
    }

    /**
     * Inserts an {@code instance_agent_resource} grant row (Python {@code _bind_agent} / {@code _grant_config}).
     *
     * @param handler DB handler
     * @param clusterId instance
     * @param resourceId resource id
     * @param templateId bound agent template id
     */
    static void grant(DbHandler handler, String clusterId, String resourceId, String templateId) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", clusterId);
        row.put("resource_id", resourceId);
        row.put("resource_name", resourceId);
        row.put("ref_template_id", templateId);
        row.put("enabled", true);
        row.put("match_expr", new ArrayList<>());
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(), row);
    }

    /**
     * Inserts a {@code skill_prebuilt_template} row.
     *
     * @param handler DB handler
     * @param templateId template id
     */
    static void insertSkill(DbHandler handler, String templateId) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", "Preset skill");
        row.put("skill_id", "skill-1");
        row.put("source_id", "src-1");
        row.put("version_id", "v1");
        row.put("enabled", true);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(TemplateModels.SKILL_PREBUILT_TEMPLATE_TABLE_DEF.tableName(), row);
    }
}
