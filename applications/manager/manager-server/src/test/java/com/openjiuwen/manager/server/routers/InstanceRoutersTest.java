/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.provider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.App;
import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.instance.ClusterIdentity;
import com.openjiuwen.manager.server.core.instance.ComponentStatus;
import com.openjiuwen.manager.server.core.instance.ConfigHostProbe;
import com.openjiuwen.manager.server.core.instance.InstanceDataLifecycle;
import com.openjiuwen.manager.server.core.instance.InstanceLinkBindingService;
import com.openjiuwen.manager.server.core.instance.InstanceService;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.instance.InstanceTestSupport;
import com.openjiuwen.manager.server.core.instance.RuntimeIdentity;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.openjiuwen.manager.server.schedulers.HeartbeatScanner;
import com.openjiuwen.manager.server.security.Keys;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.validation.Validation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

/**
 * HTTP tests of {@link InstanceRouters}. Ports tests/unit_tests/manager/test_instance_routers.py: a standalone
 * MockMvc over the real instance services and a temporary SQLite database, with the admin guard, Gateway / Runtime
 * reachability and config pushes stubbed like the Python {@code manager_api} fixture (conftest.py).
 *
 * @since 2026-12-18
 */
class InstanceRoutersTest {
    private static final String BASE = "/api/v1/instances";
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    @TempDir
    Path tmp;

    private DbHandler db;
    private MockMvc mvc;
    private ObjectMapper json;
    private HeartbeatScanner scanner;

    @BeforeEach
    void setUp() {
        db = InstanceTestSupport.openSqlite(tmp);
        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.requireGatewayEndpoint(anyString())).thenReturn("http://gw");
        InstanceServiceModule module = InstanceTestSupport.module(mock(LogMaskingRule.class), endpoint,
                mock(InstanceDataLifecycle.class), mock(RuntimeConfigSync.class), mock(ClusterIdentity.class),
                mock(Keys.class));
        DevMode devMode = mock(DevMode.class);
        ConfigHostProbe probe = mock(ConfigHostProbe.class);
        when(probe.checkConfigHostAlive(anyString(), anyString(), anyDouble())).thenReturn(false);
        InstanceService service = new InstanceService(db, module, devMode, probe,
                provider(mock(RuntimeIdentity.class)), provider(mock(InstanceDataLifecycle.class)));
        scanner = new HeartbeatScanner(probe, provider(module), devMode, new Settings(key -> null));
        AuthGuards guards = mock(AuthGuards.class);
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new App().managerJacksonCustomizer().customize(builder);
        json = builder.build();
        InstanceRouters routers = new InstanceRouters(guards, db, service, new InstanceLinkBindingService(db),
                mock(ComponentStatus.class), scanner, json);
        // The app validates the @Validated controller through a method-validation proxy
        // (MethodValidationPostProcessor); standalone MockMvc needs the same proxy for the query constraints.
        ProxyFactory proxy = new ProxyFactory(routers);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new MethodValidationInterceptor(Validation.buildDefaultValidatorFactory().getValidator()));
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy())
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new StringHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    @AfterEach
    void tearDown() {
        scanner.stop();
        db.disconnect();
    }

    private static Map<String, Object> createBody(String name, String gatewayHost, String runtimeHost) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cluster_name", name);
        body.put("created_by", "ut-tester");
        body.put("description", "manager API unit test instance");
        body.put("namespace", "default");
        body.put("space_id", "default");
        body.put("gateway_host", gatewayHost);
        body.put("runtime_host", runtimeHost);
        return body;
    }

    private static Map<String, Object> createBody(String name) {
        return createBody(name, "http://127.0.0.1:18080", "http://127.0.0.1:18081");
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        response.setCharacterEncoding("UTF-8");
        return response;
    }

    private MockHttpServletResponse sendJson(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return send(request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(), MAP);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(MockHttpServletResponse response) throws Exception {
        return (Map<String, Object>) body(response).get("data");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> items(MockHttpServletResponse response) throws Exception {
        return (List<Map<String, Object>>) data(response).get("items");
    }

    private String create(Map<String, Object> body) throws Exception {
        MockHttpServletResponse response = sendJson(post(BASE + "/"), body);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return (String) data(response).get("cluster_id");
    }

    @Test
    void instanceCrud_createListGetPatchDelete_roundTrips() throws Exception {
        // Given / When: create
        MockHttpServletResponse created = sendJson(post(BASE + "/"), createBody("ut-instance-crud"));

        // Then
        assertThat(created.getStatus()).isEqualTo(200);
        assertThat(body(created)).containsEntry("code", 200).containsEntry("message", "success");
        String jid = (String) data(created).get("cluster_id");
        assertThat(UUID.fromString(jid).toString()).isEqualTo(jid);
        assertThat(data(created)).containsEntry("gateway_status", "online").containsEntry("runtime_status",
                "online");

        MockHttpServletResponse fetched = send(get(BASE + "/" + jid));
        assertThat(fetched.getStatus()).isEqualTo(200);
        assertThat(data(fetched)).containsEntry("cluster_name", "ut-instance-crud")
                .containsEntry("created_by", "ut-tester").containsEntry("data", null);

        MockHttpServletResponse listed = send(get(BASE + "/").param("page", "1").param("page_size", "20"));
        assertThat(listed.getStatus()).isEqualTo(200);
        assertThat(items(listed)).anyMatch(item -> jid.equals(item.get("cluster_id")));
        assertThat(data(listed)).containsEntry("total", 1).containsEntry("page", 1).containsEntry("page_size", 20);

        Map<String, Object> patchBody = new LinkedHashMap<>();
        patchBody.put("description", "updated by ut");
        patchBody.put("cluster_name", "ut-renamed");
        MockHttpServletResponse patched = sendJson(patch(BASE + "/" + jid), patchBody);
        assertThat(patched.getStatus()).isEqualTo(200);
        assertThat(data(patched)).containsEntry("description", "updated by ut")
                .containsEntry("cluster_name", "ut-renamed");

        MockHttpServletResponse deleted = send(delete(BASE + "/" + jid));
        assertThat(deleted.getStatus()).isEqualTo(200);
        assertThat(data(deleted)).isEqualTo(Map.of("deleted", true));
        MockHttpServletResponse missing = send(get(BASE + "/" + jid));
        assertThat(missing.getStatus()).isEqualTo(404);
        assertThat(body(missing)).isEqualTo(Map.of("detail", "instance not found"));
    }

    @Test
    void createAndList_pathWithoutTrailingSlash_notFoundLikeRedirectSlashesFalse() throws Exception {
        // Given / When
        MockHttpServletResponse created = sendJson(post(BASE), createBody("ut-no-slash"));
        MockHttpServletResponse listed = send(get(BASE));

        // Then: Python mounts only "/api/v1/instances/" and never redirects
        assertThat(created.getStatus()).isEqualTo(404);
        assertThat(listed.getStatus()).isEqualTo(404);
    }

    @Test
    void listInstances_search_filtersByNameAndId() throws Exception {
        // Given
        String jid = create(createBody("ut-search-target"));

        // When
        MockHttpServletResponse byName = send(get(BASE + "/").param("page", "1").param("page_size", "50")
                .param("search", "ut-search-target"));
        MockHttpServletResponse byId = send(get(BASE + "/").param("page", "1").param("page_size", "50")
                .param("search", jid.substring(0, 8)));
        MockHttpServletResponse missing = send(get(BASE + "/").param("page", "1").param("page_size", "50")
                .param("search", "ut-search-not-exists-xyz"));

        // Then
        assertThat(items(byName)).extracting(item -> item.get("cluster_name")).contains("ut-search-target");
        assertThat(items(byId)).extracting(item -> item.get("cluster_id")).contains(jid);
        assertThat(missing.getStatus()).isEqualTo(200);
        assertThat(items(missing)).isEmpty();
    }

    @Test
    void listInstances_sortByName_ascAndDesc() throws Exception {
        // Given
        List<String> ids = new ArrayList<>();
        int idx = 0;
        for (String name : List.of("ut-sort-zzz", "ut-sort-aaa")) {
            int base = 20000 + idx * 100;
            ids.add(create(createBody(name, "http://127.0.0.1:" + base, "http://127.0.0.1:" + (base + 1))));
            idx++;
        }

        // When
        MockHttpServletResponse asc = send(get(BASE + "/").param("page", "1").param("page_size", "50")
                .param("sort_by", "cluster_name").param("sort_order", "asc"));
        MockHttpServletResponse desc = send(get(BASE + "/").param("page", "1").param("page_size", "50")
                .param("sort_by", "cluster_name").param("sort_order", "desc"));

        // Then
        assertThat(items(asc)).filteredOn(item -> ids.contains(item.get("cluster_id")))
                .extracting(item -> item.get("cluster_name")).containsExactly("ut-sort-aaa", "ut-sort-zzz");
        assertThat(items(desc)).filteredOn(item -> ids.contains(item.get("cluster_id")))
                .extracting(item -> item.get("cluster_name")).containsExactly("ut-sort-zzz", "ut-sort-aaa");
    }

    @Test
    void healthProbe_post_returnsStatistics() throws Exception {
        // Given
        create(createBody("ut-probe"));

        // When
        MockHttpServletResponse response = send(post(BASE + "/health-probe"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(data(response)).containsKeys("probed", "alive", "dead", "skipped")
                .containsEntry("probed", 2).containsEntry("dead", 2);
    }

    @Test
    void getAndPatch_unknownInstance_notFound() throws Exception {
        // Given / When
        MockHttpServletResponse fetched = send(get(BASE + "/sp-does-not-exist"));
        MockHttpServletResponse patched = sendJson(patch(BASE + "/sp-does-not-exist"),
                Map.of("description", "noop"));
        MockHttpServletResponse deleted = send(delete(BASE + "/sp-does-not-exist"));

        // Then
        assertThat(fetched.getStatus()).isEqualTo(404);
        assertThat(patched.getStatus()).isEqualTo(404);
        assertThat(body(patched)).isEqualTo(Map.of("detail", "instance not found"));
        assertThat(deleted.getStatus()).isEqualTo(404);
    }

    @Test
    void create_duplicateGatewayHost_badRequest() throws Exception {
        // Given
        create(createBody("ut-host-dup-gateway-a"));

        // When
        MockHttpServletResponse dup = sendJson(post(BASE + "/"), createBody("ut-host-dup-gateway-b"));

        // Then
        assertThat(dup.getStatus()).isEqualTo(400);
        assertThat((String) body(dup).get("detail")).contains("gateway_host already in use");
    }

    @Test
    void create_duplicateRuntimeHost_badRequest() throws Exception {
        // Given
        create(createBody("ut-host-dup-runtime-a"));
        Map<String, Object> dupBody = createBody("ut-host-dup-runtime-b");
        dupBody.put("gateway_host", "http://127.0.0.1:28080");

        // When
        MockHttpServletResponse dup = sendJson(post(BASE + "/"), dupBody);

        // Then
        assertThat(dup.getStatus()).isEqualTo(400);
        assertThat((String) body(dup).get("detail")).contains("runtime_host already in use");
    }

    @Test
    void create_sameHostInOtherColumn_allowed() throws Exception {
        // Given
        Map<String, Object> first = createBody("ut-host-cross-col-a");
        create(first);
        Map<String, Object> second = createBody("ut-host-cross-col-b");
        second.put("gateway_host", "http://127.0.0.1:28080");
        second.put("runtime_host", first.get("gateway_host"));

        // When
        MockHttpServletResponse response = sendJson(post(BASE + "/"), second);

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void update_duplicateConfigHost_badRequestButOwnHostWithSlashAllowed() throws Exception {
        // Given
        Map<String, Object> first = createBody("ut-host-update-a");
        create(first);
        String secondJid = create(createBody("ut-host-update-b", "http://127.0.0.1:38080",
                "http://127.0.0.1:38081"));

        // When
        MockHttpServletResponse conflict = sendJson(patch(BASE + "/" + secondJid),
                Map.of("gateway_host", first.get("gateway_host")));
        MockHttpServletResponse keep = sendJson(patch(BASE + "/" + secondJid),
                Map.of("gateway_host", "http://127.0.0.1:38080/"));

        // Then
        assertThat(conflict.getStatus()).isEqualTo(400);
        assertThat((String) body(conflict).get("detail")).contains("gateway_host already in use");
        assertThat(keep.getStatus()).isEqualTo(200);
        assertThat(data(keep)).containsEntry("gateway_host", "http://127.0.0.1:38080");
    }

    @Test
    void linkBinding_lifecycle_bindConflictUnbind() throws Exception {
        // Given
        String jid = create(createBody("ut-link", "http://gateway-a:8775", "http://runtime-a:8091"));
        Map<String, Object> bind = new LinkedHashMap<>();
        bind.put("mtls_binding_id", "binding-a");
        bind.put("mtls_binding_epoch", 1);
        bind.put("mtls_gateway_endpoint", "gateway-a:8775");
        bind.put("mtls_runtime_endpoint", "runtime-a:8091");
        bind.put("manager_cert_fingerprint", "a".repeat(64));
        bind.put("gateway_cert_fingerprint", "b".repeat(64));
        bind.put("runtime_cert_fingerprint", "c".repeat(64));
        bind.put("agentserver_cert_fingerprint", "d".repeat(64));
        bind.put("trust_bundle_ref", "secret://namespace/link-ca");
        bind.put("updated_by", "admin");

        // When
        MockHttpServletResponse missingBefore = send(get(BASE + "/" + jid + "/link-binding"));
        MockHttpServletResponse bound = sendJson(put(BASE + "/" + jid + "/link-binding"), bind);
        bind.put("mtls_binding_id", "binding-other");
        MockHttpServletResponse conflict = sendJson(put(BASE + "/" + jid + "/link-binding"), bind);
        MockHttpServletResponse unknown = sendJson(put(BASE + "/missing/link-binding"), bind);
        MockHttpServletResponse emptyOperator = send(delete(BASE + "/" + jid + "/link-binding")
                .param("updated_by", ""));
        MockHttpServletResponse unbound = send(delete(BASE + "/" + jid + "/link-binding"));

        // Then
        assertThat(missingBefore.getStatus()).isEqualTo(404);
        assertThat(body(missingBefore)).isEqualTo(Map.of("detail", "link binding not found"));
        assertThat(bound.getStatus()).as(bound.getContentAsString()).isEqualTo(200);
        assertThat(data(bound)).containsEntry("status", "bound").containsEntry("mtls_binding_epoch", 1)
                .containsEntry("protocol_version", "0.0.1");
        assertThat(conflict.getStatus()).isEqualTo(409);
        assertThat(body(conflict)).isEqualTo(Map.of("detail", "instance already has an active link binding"));
        assertThat(unknown.getStatus()).isEqualTo(404);
        assertThat(body(unknown)).isEqualTo(Map.of("detail", "instance not found"));
        assertThat(emptyOperator.getStatus()).isEqualTo(422);
        assertThat(unbound.getStatus()).isEqualTo(200);
        assertThat(data(unbound)).containsEntry("status", "unbound").containsEntry("rotation_required", true)
                .containsEntry("updated_by", "system").containsEntry("mtls_binding_epoch", 2);
    }

    @Test
    void podsAndRequestVolume_noSnapshot_placeholders() throws Exception {
        // Given
        String jid = create(createBody("ut-pods"));

        // When
        MockHttpServletResponse pods = send(get(BASE + "/" + jid + "/pods").param("include_metrics", "true"));
        MockHttpServletResponse volume = send(get(BASE + "/" + jid + "/request-volume"));
        MockHttpServletResponse missing = send(get(BASE + "/nope/request-volume"));

        // Then
        assertThat(data(pods)).containsEntry("source", "no_snapshot").containsEntry("stale", true)
                .containsEntry("snapshot_age_seconds", null).containsEntry("namespace", "default")
                .containsEntry("total", 0).containsEntry("include_metrics_requested", true)
                .containsEntry("pods", List.of());
        assertThat(data(volume)).containsEntry("cluster_id", jid).containsEntry("snapshot_time", null)
                .containsEntry("stale", true).containsEntry("request_volume", null).containsEntry("summary", null)
                .doesNotContainKey("snapshot_age_seconds");
        assertThat(missing.getStatus()).isEqualTo(404);
    }

    @Test
    void requestVolumeHelpers_legacyKeys_normalisedAndSummarised() {
        // Given
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("gateway_queued", 2);
        raw.put("sm_queued", 3);
        raw.put("sm_running", 0);
        raw.put("gateway_running", 4);
        raw.put("requests_finished_total", "7");
        raw.put("pods_in_use", null);

        // When
        Map<String, Object> normalized = InstanceRouters.normalizeRequestVolume(raw);
        Map<String, Object> summary = InstanceRouters.buildRequestVolumeSummary(normalized);

        // Then
        assertThat(normalized).containsEntry("service_manager_queued", 3).containsEntry("service_manager_running", 0)
                .containsEntry("requests_finished_total", 7).containsEntry("pods_in_use", 0);
        assertThat(summary).containsExactly(Map.entry("queued_requests", 5), Map.entry("running_requests", 4),
                Map.entry("finished_requests", 7), Map.entry("active_pods", 0), Map.entry("idle_pods", 0));
    }
}
