/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.openjiuwen.manager.server.core.importexport.AdapterRegistry;
import com.openjiuwen.manager.server.core.importexport.IdentityServiceUnavailableError;
import com.openjiuwen.manager.server.core.importexport.ImportExportAdapter;
import com.openjiuwen.manager.server.core.importexport.ImportExportContext;
import com.openjiuwen.manager.server.core.importexport.SheetData;
import com.openjiuwen.manager.server.core.importexport.Workbook;
import com.openjiuwen.manager.server.core.importexport.WorkbookData;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.runtime.foundation.db.DbHandler;

/**
 * Port of the route case of tests/unit_tests/manager/test_import_export_identity.py
 * ({@code test_import_export_routes_report_identity_unavailable}) plus the route contract of
 * manager_server/routers/import_export_routers.py (status mapping, confirmation token, filenames, body checks).
 *
 * <p>The Python test monkeypatches {@code _adapter}; here a fake adapter is registered in a fresh
 * {@link AdapterRegistry} and the admin guard is a mock that admits every request.
 *
 * @since 2026-12-18
 */
class ImportExportRoutersTest {
    private static final String BASE = "/api/v1/import-export/cluster";

    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private AdapterRegistry registry;
    private MockMvc mvc;
    private FakeAdapter adapter;

    @BeforeEach
    void setUp() {
        AuthGuards authGuards = mock(AuthGuards.class);
        CurrentUser admin = new CurrentUser("manager", "admin-1", true, List.of(), null);
        when(authGuards.getCurrentUser(nullable(String.class))).thenReturn(admin);
        when(authGuards.requireManagerSurface(any())).thenReturn(admin);
        when(authGuards.requireAdmin(any())).thenReturn(admin);
        registry = new AdapterRegistry();
        adapter = new FakeAdapter("cluster");
        registry.register(adapter);
        ImportExportRouters controller = new ImportExportRouters(mock(DbHandler.class), registry, authGuards);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    // ------------------------------------------------------------------ identity unavailable

    @ParameterizedTest
    @ValueSource(strings = {"export-one", "export-many", "preflight", "import"})
    void routes_identityUnavailable_return503WithDetail(String operation) throws Exception {
        // Given
        Function<Object, Object> unavailable = ignored -> {
            throw new IdentityServiceUnavailableError("identity center is unavailable");
        };
        adapter.behaviour = unavailable;
        adapter.exportMany = true;
        byte[] payload = clusterWorkbook();

        // When
        MockHttpServletResponse response;
        if ("export-one".equals(operation)) {
            response = perform(get(BASE + "/cluster-1/export"));
        } else if ("export-many".equals(operation)) {
            response = perform(post(BASE + "/export").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"resource_ids\": [\"cluster-1\"]}"));
        } else if ("import".equals(operation)) {
            response = perform(post(BASE + "/import").param("confirmation_token", sha256(payload))
                    .content(payload));
        } else {
            response = perform(post(BASE + "/preflight").content(payload));
        }

        // Then
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(json(response)).isEqualTo(mapper.readTree("{\"detail\": \"identity center is unavailable\"}"));
    }

    // ------------------------------------------------------------------ formats / adapter lookup

    @Test
    void listFormats_registeredAdapters_sortedResourceTypes() throws Exception {
        // Given
        registry.register(new FakeAdapter("Model"));

        // When
        MockHttpServletResponse response = perform(get("/api/v1/import-export/formats"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response)).isEqualTo(mapper.readTree(
                "{\"code\": 200, \"message\": \"success\", \"data\": {\"resource_types\": [\"cluster\", \"model\"]}}"));
    }

    @Test
    void exportResource_unknownType_returns404WithQuotedKeyError() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/api/v1/import-export/Nope/x/export"));

        // Then
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(json(response).get("detail").asText())
                .isEqualTo("'unsupported import/export resource type: nope'");
    }

    // ------------------------------------------------------------------ export

    @Test
    void exportResource_success_streamsXlsxWithSafeFilenameAndOperator() throws Exception {
        // Given
        adapter.workbook = new WorkbookData("cluster", "cluster-1", "..My Cluster/éx..", List.of(
                new SheetData("01_Cluster", List.of("cluster_id"), List.of(Map.of("cluster_id", "cluster-1")))));

        // When
        MockHttpServletResponse response = perform(get(BASE + "/cluster-1/export"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType())
                .isEqualTo("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        assertThat(response.getHeader("Content-Disposition"))
                .isEqualTo("attachment; filename=\"My_Cluster_x-cluster-1.xlsx\"");
        assertThat(Workbook.loadWorkbookData(response.getContentAsByteArray(), "cluster").resourceId())
                .isEqualTo("cluster-1");
        assertThat(adapter.lastContext.operatorId()).isEqualTo("admin-1");
        assertThat(adapter.calls).containsExactly("export:cluster-1");
    }

    @Test
    void exportResource_blankResourceName_fallsBackToResourceType() throws Exception {
        // Given
        adapter.workbook = new WorkbookData("cluster", "c9", "._.", List.of());

        // When
        MockHttpServletResponse response = perform(get(BASE + "/c9/export"));

        // Then
        assertThat(response.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"cluster-c9.xlsx\"");
    }

    @Test
    void exportResource_lookupAndValueErrors_map404And400() throws Exception {
        // Given
        adapter.behaviour = ignored -> {
            throw new NoSuchElementException("cluster not found: x");
        };

        // When
        MockHttpServletResponse missing = perform(get(BASE + "/x/export"));
        adapter.behaviour = ignored -> {
            throw new IllegalArgumentException("bad value");
        };
        MockHttpServletResponse invalid = perform(get(BASE + "/x/export"));

        // Then
        assertThat(missing.getStatus()).isEqualTo(404);
        assertThat(json(missing).get("detail").asText()).isEqualTo("cluster not found: x");
        assertThat(invalid.getStatus()).isEqualTo(400);
        assertThat(json(invalid).get("detail").asText()).isEqualTo("bad value");
    }

    @Test
    void exportResources_withoutExportMany_rejectsSeveralIdsAndDeduplicates() throws Exception {
        // Given: an adapter without export_many

        // When
        MockHttpServletResponse several = perform(post(BASE + "/export").contentType(MediaType.APPLICATION_JSON)
                .content("{\"resource_ids\": [\"a\", \"b\"]}"));
        MockHttpServletResponse duplicates = perform(post(BASE + "/export")
                .contentType(MediaType.APPLICATION_JSON).content("{\"resource_ids\": [\" a \", \"a\", \"  \"]}"));

        // Then
        assertThat(several.getStatus()).isEqualTo(400);
        assertThat(json(several).get("detail").asText()).isEqualTo("cluster only supports one resource per export");
        assertThat(duplicates.getStatus()).isEqualTo(200);
        assertThat(adapter.calls).containsExactly("export:a");
    }

    @Test
    void exportResources_withExportMany_passesUniqueStrippedIdsInOrder() throws Exception {
        // Given
        adapter.exportMany = true;

        // When
        MockHttpServletResponse response = perform(post(BASE + "/export").contentType(MediaType.APPLICATION_JSON)
                .content("{\"resource_ids\": [\"b\", \" a\", \"b \", \"\"]}"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(adapter.calls).containsExactly("export_many:[b, a]");
    }

    @Test
    void exportResources_blankOrEmptyIds_rejected() throws Exception {
        // Given / When
        MockHttpServletResponse blank = perform(post(BASE + "/export").contentType(MediaType.APPLICATION_JSON)
                .content("{\"resource_ids\": [\" \", \"\"]}"));
        MockHttpServletResponse empty = perform(post(BASE + "/export").contentType(MediaType.APPLICATION_JSON)
                .content("{\"resource_ids\": []}"));

        // Then
        assertThat(blank.getStatus()).isEqualTo(400);
        assertThat(json(blank).get("detail").asText()).isEqualTo("resource_ids is required");
        assertThat(empty.getStatus()).isEqualTo(422);
        assertThat(adapter.calls).isEmpty();
    }

    // ------------------------------------------------------------------ preflight / import

    @Test
    void preflightImport_validWorkbook_addsSha256ConfirmationToken() throws Exception {
        // Given
        byte[] payload = clusterWorkbook();
        adapter.behaviour = ignored -> new LinkedHashMap<>(Map.of("actions", List.of()));

        // When
        MockHttpServletResponse response = perform(post(BASE + "/preflight").content(payload));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode data = json(response).get("data");
        assertThat(data.get("confirmation_token").asText()).isEqualTo(sha256(payload));
        assertThat(data.get("actions").isArray()).isTrue();
        assertThat(adapter.calls).containsExactly("preflight:cluster-1");
    }

    @Test
    void preflightImport_invalidWorkbook_returns400() throws Exception {
        // Given / When
        MockHttpServletResponse empty = perform(post(BASE + "/preflight"));
        MockHttpServletResponse wrongType = perform(post("/api/v1/import-export/model/preflight")
                .content(clusterWorkbook()));

        // Then
        assertThat(empty.getStatus()).isEqualTo(400);
        assertThat(json(empty).get("detail").asText()).isEqualTo("workbook is empty");
        assertThat(wrongType.getStatus()).isEqualTo(400);
        assertThat(json(wrongType).get("detail").asText())
                .isEqualTo("workbook resource_type 'cluster' does not match 'model'");
    }

    @Test
    void importResource_tokenMismatch_returns409BeforeParsing() throws Exception {
        // Given
        byte[] payload = clusterWorkbook();

        // When
        MockHttpServletResponse response = perform(post(BASE + "/import")
                .param("confirmation_token", "0".repeat(64)).content(payload));

        // Then
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).get("detail").asText()).isEqualTo("workbook changed after preflight");
        assertThat(adapter.calls).isEmpty();
    }

    @Test
    void importResource_tokenWrongLengthOrMissing_returns422() throws Exception {
        // Given
        byte[] payload = clusterWorkbook();

        // When
        MockHttpServletResponse shortToken = perform(post(BASE + "/import")
                .param("confirmation_token", "abc").content(payload));
        MockHttpServletResponse missing = perform(post(BASE + "/import").content(payload));

        // Then
        assertThat(shortToken.getStatus()).isEqualTo(422);
        assertThat(json(shortToken).get("detail").get(0).get("loc").toString())
                .isEqualTo("[\"query\",\"confirmation_token\"]");
        assertThat(missing.getStatus()).isEqualTo(422);
        assertThat(adapter.calls).isEmpty();
    }

    @Test
    void importResource_valueErrorFromAdapter_returns409() throws Exception {
        // Given
        byte[] payload = clusterWorkbook();
        adapter.behaviour = ignored -> {
            throw new IllegalArgumentException("role sheet mismatch");
        };

        // When
        MockHttpServletResponse response = perform(post(BASE + "/import")
                .param("confirmation_token", sha256(payload)).content(payload));

        // Then
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).get("detail").asText()).isEqualTo("role sheet mismatch");
    }

    @Test
    void importResource_success_returnsAdapterResult() throws Exception {
        // Given
        byte[] payload = clusterWorkbook();
        adapter.behaviour = ignored -> new LinkedHashMap<>(Map.of("created", 1));

        // When
        MockHttpServletResponse response = perform(post(BASE + "/import")
                .param("confirmation_token", sha256(payload)).content(payload));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response)).isEqualTo(mapper.readTree(
                "{\"code\": 200, \"message\": \"success\", \"data\": {\"created\": 1}}"));
        assertThat(adapter.calls).containsExactly("apply:cluster-1");
    }

    // ------------------------------------------------------------------ helpers

    private MockHttpServletResponse perform(RequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return mapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static byte[] clusterWorkbook() {
        return Workbook.dumpWorkbook(new WorkbookData("cluster", "cluster-1", "Cluster", List.of(
                new SheetData("01_Cluster", List.of("cluster_id"), List.of(Map.of("cluster_id", "cluster-1"))))));
    }

    private static String sha256(byte[] raw) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
    }

    /** Adapter double; {@code behaviour} replaces every operation's result when set. */
    private static final class FakeAdapter implements ImportExportAdapter {
        private final String type;
        private final List<String> calls = new ArrayList<>();
        private Function<Object, Object> behaviour;
        private boolean exportMany;
        private WorkbookData workbook;
        private ImportExportContext lastContext;

        FakeAdapter(String type) {
            this.type = type;
        }

        @Override
        public String resourceType() {
            return type;
        }

        @Override
        public WorkbookData export(ImportExportContext context, String resourceId) {
            lastContext = context;
            if (behaviour != null) {
                behaviour.apply(resourceId);
            }
            calls.add("export:" + resourceId);
            return workbook != null ? workbook : new WorkbookData(type, resourceId, "Name", List.of());
        }

        @Override
        public boolean supportsExportMany() {
            return exportMany;
        }

        @Override
        public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
            lastContext = context;
            if (behaviour != null) {
                behaviour.apply(resourceIds);
            }
            calls.add("export_many:" + resourceIds);
            return new WorkbookData(type, String.join(",", resourceIds), "Many", List.of());
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<String, Object> preflight(ImportExportContext context, WorkbookData data) {
            lastContext = context;
            Object result = behaviour == null ? new LinkedHashMap<>() : behaviour.apply(data);
            calls.add("preflight:" + data.resourceId());
            return (Map<String, Object>) result;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<String, Object> apply(ImportExportContext context, WorkbookData data) {
            lastContext = context;
            Object result = behaviour == null ? new LinkedHashMap<>() : behaviour.apply(data);
            calls.add("apply:" + data.resourceId());
            return (Map<String, Object>) result;
        }
    }
}
