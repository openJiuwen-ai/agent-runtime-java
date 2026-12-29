/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.openjiuwen.manager.server.core.deployment.DeploymentService;
import com.openjiuwen.manager.server.core.deployment.DeploymentTestSupport;
import com.openjiuwen.manager.server.core.deployment.EnvBuilder;
import com.openjiuwen.manager.server.core.deployment.Toolkit;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import jakarta.validation.Validation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_deployment_routers.py: defaults / create / list / detail / logs / cancel
 * (the executor is not started, pure CRUD surface). The snapshot sync case lives in
 * {@code core.deployment.ServiceTest}.
 *
 * @since 2026-12-18
 */
class DeploymentRoutersTest {
    private static final String DEPLOYMENTS = "/api/v1/deployments";

    private static final String AUTH = "Bearer admin-token";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private Toolkit toolkit;

    private Settings settings;

    private AuthGuards authGuards;

    private MockMvc mvc;

    private final ObjectMapper mapper = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    @BeforeEach
    void setUp() {
        handler = DeploymentTestSupport.openSqlite(tmp);
        settings = DeploymentTestSupport.settings();
        toolkit = DeploymentTestSupport.availableToolkit();
        EnvBuilder envBuilder = DeploymentTestSupport.envBuilder(settings, Map.of());
        DeploymentService service = DeploymentTestSupport.deploymentService(handler, envBuilder, toolkit);
        authGuards = mock(AuthGuards.class);
        CurrentUser admin = new CurrentUser("manager", "admin-1", true, List.of(), "Admin");
        when(authGuards.getCurrentUser(AUTH)).thenReturn(admin);
        when(authGuards.getCurrentUser(null)).thenThrow(new HttpException(401, "unauthorized"));
        when(authGuards.requireManagerSurface(any())).thenAnswer(inv -> inv.getArgument(0));
        when(authGuards.requireAdmin(any())).thenAnswer(inv -> inv.getArgument(0));
        // The app validates the @Validated controller through a method-validation proxy
        // (MethodValidationPostProcessor); standalone MockMvc needs the same proxy for the query constraints.
        ProxyFactory proxy = new ProxyFactory(new DeploymentRouters(authGuards, service, toolkit, settings));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new MethodValidationInterceptor(Validation.buildDefaultValidatorFactory().getValidator()));
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy())
            .setControllerAdvice(new AppErrorModule())
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
            .build();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static Map<String, String> baseEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("AGENT_RUNTIME_IMAGE", "swr.example/agent-runtime:1.0");
        env.put("JIUWENBOX_IMAGE", "swr.example/jiuwenswarm-sandbox:1.0");
        return env;
    }

    private MvcResult call(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", AUTH)).andReturn();
    }

    private MvcResult send(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return call(request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsByteArray());
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json(result).get("data");
    }

    private String create(Map<String, Object> body) throws Exception {
        MvcResult result = send(post(DEPLOYMENTS + "/"), body);
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        return data(result).get("deployment_id").asText();
    }

    private static Map<String, Object> createBody(String namespace, String clusterName) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("namespace", namespace);
        body.put("cluster_name", clusterName);
        body.put("env", baseEnv());
        return body;
    }

    @Test
    void getDefaults_seededFromEnvCustom_maskedAndFiltered() throws Exception {
        // Given: the seed source is pinned (.env.custom is the only source of truth)
        when(toolkit.parseEnvCustom()).thenReturn(Map.of(
            "MARIADB_IMAGE", "swr.example/mariadb-amd64:11.8",
            "MANAGER_SERVER_IMAGE", "swr.example/manager-server:15y",
            "MARIADB_ROOT_PASSWORD", "Root@123456",
            "CLUSTER_TYPE", "k8s"));

        // When
        MvcResult result = call(get(DEPLOYMENTS + "/defaults"));

        // Then
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = json(result);
        assertThat(body.get("code").asInt()).isEqualTo(200);
        assertThat(body.get("message").asText()).isEqualTo("success");
        JsonNode data = body.get("data");
        assertThat(data.get("available").asBoolean()).isTrue();
        assertThat(data.has("tool_version")).isTrue();
        assertThat(data.get("deploy_enabled").asBoolean()).isTrue();
        assertThat(data.get("unavailable_reason").asText()).isEmpty();
        JsonNode env = data.get("env");
        assertThat(env.get("MARIADB_IMAGE").asText()).isEqualTo("swr.example/mariadb-amd64:11.8");
        assertThat(env.has("CLUSTER_TYPE")).isFalse();
        assertThat(env.has("MANAGER_SERVER_IMAGE")).isFalse();
        assertThat(env.has("MANAGER_WEB_REPLICAS")).isFalse();
        env.fields().forEachRemaining(field -> {
            if (field.getKey().contains("PASSWORD") || field.getKey().contains("SECRET")) {
                assertThat(field.getValue().asText()).isIn("", "******");
            }
        });

        // When: PUT a real password, read back masked
        MvcResult updated = send(put(DEPLOYMENTS + "/defaults"),
            Map.of("env", Map.of("MARIADB_ROOT_PASSWORD", "Secret@1")));

        // Then
        assertThat(updated.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(updated).get("env").get("MARIADB_ROOT_PASSWORD").asText()).isEqualTo("******");
    }

    @Test
    void putDefaults_maskRoundtripAndUnknownKey_matchPython() throws Exception {
        // Given / When
        MvcResult first = send(put(DEPLOYMENTS + "/defaults"),
            Map.of("env", Map.of("GATEWAY_REPLICAS", "3", "MARIADB_ROOT_PASSWORD", "NewP@ss")));

        // Then
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(first).get("env").get("GATEWAY_REPLICAS").asText()).isEqualTo("3");
        assertThat(data(first).get("env").get("MARIADB_ROOT_PASSWORD").asText()).isEqualTo("******");

        // When: echoing the mask back does not overwrite the real password
        MvcResult masked = send(put(DEPLOYMENTS + "/defaults"),
            Map.of("env", Map.of("MARIADB_ROOT_PASSWORD", "******")));
        MvcResult unknown = send(put(DEPLOYMENTS + "/defaults"), Map.of("env", Map.of("NOT_A_KEY", "x")));
        MvcResult stored = call(get(DEPLOYMENTS + "/defaults"));

        // Then
        assertThat(masked.getResponse().getStatus()).isEqualTo(200);
        assertThat(unknown.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(unknown).get("detail").asText()).isEqualTo("不支持的配置键: NOT_A_KEY");
        JsonNode env = data(stored).get("env");
        assertThat(env.has("CLUSTER_TYPE")).isFalse();
        assertThat(env.has("MODE")).isFalse();
        assertThat(new DeploymentServiceReader(handler).storedPassword()).isEqualTo("NewP@ss");
    }

    @Test
    void createListGet_flow_persistsModeAndHidesSnapshot() throws Exception {
        // Given
        Map<String, Object> body = createBody("ns-flow", "flow-instance");
        body.put("deploy_mode", "full");

        // When
        String id = create(body);
        MvcResult listed = call(get(DEPLOYMENTS + "/").param("namespace", "ns-flow"));
        MvcResult detail = call(get(DEPLOYMENTS + "/" + id));
        MvcResult logs = call(get(DEPLOYMENTS + "/" + id + "/logs"));

        // Then
        assertThat(id).startsWith("dp-");
        assertThat(listed.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(listed).get("total").asInt()).isEqualTo(1);
        assertThat(data(listed).get("items").get(0).get("deployment_id").asText()).isEqualTo(id);
        assertThat(data(listed).get("page").asInt()).isEqualTo(1);
        assertThat(data(listed).get("page_size").asInt()).isEqualTo(20);
        JsonNode task = data(detail);
        assertThat(detail.getResponse().getStatus()).isEqualTo(200);
        assertThat(task.get("status").asText()).isEqualTo("pending");
        assertThat(task.get("action").asText()).isEqualTo("up");
        assertThat(task.get("deploy_mode").asText()).isEqualTo("full");
        assertThat(task.get("params").get("env").get("AGENT_RUNTIME_DEPLOY_MODE").asText()).isEqualTo("full");
        assertThat(task.has("defaults_snapshot")).isFalse();
        assertThat(task.get("instance_jid").isNull()).isTrue();
        assertThat(task.get("created_at").asText()).endsWith("Z");
        assertThat(logs.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(logs).get("items")).isEmpty();
        assertThat(data(logs).get("last_seq").asInt()).isZero();
        assertThat(data(logs).get("truncated").asBoolean()).isFalse();
    }

    @Test
    void getDefaults_literalRoute_notSwallowedById() throws Exception {
        // Given / When
        MvcResult result = call(get(DEPLOYMENTS + "/defaults"));

        // Then
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(result).has("env")).isTrue();
    }

    @Test
    void create_sameNamespaceTwice_conflict409() throws Exception {
        // Given
        Map<String, Object> body = createBody("ns-conflict", "a");
        create(body);

        // When
        MvcResult second = send(post(DEPLOYMENTS + "/"), body);

        // Then
        assertThat(second.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(second).get("detail").asText()).startsWith("命名空间 ns-conflict 已有进行中的部署任务 (dp-");
    }

    @Test
    void create_invalidInputs_400Or422() throws Exception {
        // Given
        Map<String, Object> badNs = createBody("Bad_NS", "a");
        Map<String, Object> badKey = createBody("ns-v", "a");
        badKey.put("env", Map.of("BAD_KEY", "1"));
        Map<String, Object> badImage = createBody("ns-v", "a");
        badImage.put("env", Map.of("GATEWAY_IMAGE", "bad image"));
        Map<String, Object> badMode = createBody("ns-v", "a");
        badMode.put("deploy_mode", "off");
        Map<String, Object> noName = createBody("ns-v", "a");
        noName.remove("cluster_name");

        // When / Then
        assertThat(send(post(DEPLOYMENTS + "/"), badNs).getResponse().getStatus()).isEqualTo(400);
        assertThat(send(post(DEPLOYMENTS + "/"), badKey).getResponse().getStatus()).isEqualTo(400);
        assertThat(send(post(DEPLOYMENTS + "/"), badImage).getResponse().getStatus()).isEqualTo(400);
        assertThat(send(post(DEPLOYMENTS + "/"), badMode).getResponse().getStatus()).isEqualTo(422);
        assertThat(send(post(DEPLOYMENTS + "/"), noName).getResponse().getStatus()).isEqualTo(422);
    }

    @Test
    void create_optionalClusterId_normalizedBlankDroppedInvalidRejected() throws Exception {
        // Given
        Map<String, Object> named = createBody("ns-cluster-id", "named");
        named.put("cluster_id", " cluster-mz ");
        Map<String, Object> blank = createBody("ns-cluster-id-blank", "named");
        blank.put("cluster_id", "  ");
        Map<String, Object> invalid = createBody("ns-cluster-id-bad", "named");
        invalid.put("cluster_id", "-bad");

        // When
        String id = create(named);
        String blankId = create(blank);
        MvcResult rejected = send(post(DEPLOYMENTS + "/"), invalid);

        // Then
        assertThat(data(call(get(DEPLOYMENTS + "/" + id))).get("params").get("cluster_id").asText())
            .isEqualTo("cluster-mz");
        assertThat(data(call(get(DEPLOYMENTS + "/" + blankId))).get("params").has("cluster_id")).isFalse();
        assertThat(rejected.getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void cancel_pendingThenTerminal_cancelledThen409AndRecreateAllowed() throws Exception {
        // Given
        Map<String, Object> body = createBody("ns-cancel", "a");
        String id = create(body);

        // When
        MvcResult cancelled = call(post(DEPLOYMENTS + "/" + id + "/cancel"));
        MvcResult again = call(post(DEPLOYMENTS + "/" + id + "/cancel"));
        MvcResult recreated = send(post(DEPLOYMENTS + "/"), body);

        // Then
        assertThat(cancelled.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(cancelled).get("status").asText()).isEqualTo("cancelled");
        assertThat(again.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(again).get("detail").asText()).isEqualTo("任务已处于终态（cancelled），无法取消");
        assertThat(recreated.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void get_missingTask_404() throws Exception {
        // Given / When
        MvcResult detail = call(get(DEPLOYMENTS + "/dp-nothing"));
        MvcResult logs = call(get(DEPLOYMENTS + "/dp-nothing/logs"));
        MvcResult cancel = call(post(DEPLOYMENTS + "/dp-nothing/cancel"));

        // Then
        assertThat(detail.getResponse().getStatus()).isEqualTo(404);
        assertThat(json(detail).get("detail").asText()).isEqualTo("任务不存在");
        assertThat(logs.getResponse().getStatus()).isEqualTo(404);
        assertThat(cancel.getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void create_downAction_persistedAsDown() throws Exception {
        // Given
        Map<String, Object> body = createBody("ns-down", "down-instance");
        body.put("action", "down");

        // When
        String id = create(body);
        JsonNode task = data(call(get(DEPLOYMENTS + "/" + id)));

        // Then
        assertThat(task.get("action").asText()).isEqualTo("down");
        assertThat(task.get("params").get("action").asText()).isEqualTo("down");
    }

    @Test
    void create_envCustomTextImport_parsedFilteredExplicitWins() throws Exception {
        // Given
        String text = "# comment line ignored\n"
            + "GATEWAY_REPLICAS=\"3\"\n"
            + "WEB_REPLICAS=2\n"
            + "JIUWENBOX_IMAGE=swr.example/jiuwenswarm-sandbox:1.0\n"
            + "MARIADB_ROOT_PASSWORD=\"Imported@123\"\n"
            + "CLUSTER_TYPE=k8s\n"
            + "JUNK_LINE_WITHOUT_EQ\n";
        Map<String, Object> body = createBody("ns-import", "import-instance");
        Map<String, String> env = baseEnv();
        env.put("GATEWAY_REPLICAS", "5");
        body.put("env", env);
        body.put("env_custom_text", text);
        Map<String, Object> evil = createBody("ns-import2", "x");
        evil.put("env_custom_text", "EVIL_KEY=1");

        // When
        String id = create(body);
        JsonNode taskEnv = data(call(get(DEPLOYMENTS + "/" + id))).get("params").get("env");
        MvcResult rejected = send(post(DEPLOYMENTS + "/"), evil);

        // Then
        assertThat(taskEnv.get("GATEWAY_REPLICAS").asText()).isEqualTo("5");
        assertThat(taskEnv.get("WEB_REPLICAS").asText()).isEqualTo("2");
        assertThat(taskEnv.get("JIUWENBOX_IMAGE").asText()).startsWith("swr.example/");
        assertThat(taskEnv.get("MARIADB_ROOT_PASSWORD").asText()).isEqualTo("******");
        assertThat(taskEnv.has("CLUSTER_TYPE")).isFalse();
        assertThat(rejected.getResponse().getStatus()).isEqualTo(400);
        assertThat(json(rejected).get("detail").asText()).contains("EVIL_KEY");
    }

    @Test
    void create_toolUnavailable_503() throws Exception {
        // Given
        when(toolkit.checkToolAvailable()).thenReturn(new Toolkit.ToolAvailability(false, "缺少依赖命令: yq"));

        // When
        MvcResult result = send(post(DEPLOYMENTS + "/"), createBody("ns-off", "a"));

        // Then
        assertThat(result.getResponse().getStatus()).isEqualTo(503);
        assertThat(json(result).get("detail").asText()).isEqualTo("部署功能不可用: 缺少依赖命令: yq");
    }

    @Test
    void getManagerNamespace_setOrBlank_namespaceOrNull() throws Exception {
        // Given
        when(settings.namespace()).thenReturn(" mgr-ns ");

        // When
        MvcResult set = call(get(DEPLOYMENTS + "/manager-namespace"));
        when(settings.namespace()).thenReturn("  ");
        MvcResult blank = call(get(DEPLOYMENTS + "/manager-namespace"));

        // Then
        assertThat(data(set).get("namespace").asText()).isEqualTo("mgr-ns");
        assertThat(data(blank).get("namespace").isNull()).isTrue();
    }

    @Test
    void listAndLogs_invalidQuery_422() throws Exception {
        // Given
        String id = create(createBody("ns-q", "a"));

        // When / Then
        assertThat(call(get(DEPLOYMENTS + "/").param("page", "0")).getResponse().getStatus()).isEqualTo(422);
        assertThat(call(get(DEPLOYMENTS + "/").param("page_size", "201")).getResponse().getStatus()).isEqualTo(422);
        assertThat(call(get(DEPLOYMENTS + "/" + id + "/logs").param("limit", "0")).getResponse().getStatus())
            .isEqualTo(422);
        assertThat(call(get(DEPLOYMENTS + "/" + id + "/logs").param("after_seq", "-1")).getResponse().getStatus())
            .isEqualTo(422);
    }

    @Test
    void anyRoute_missingToken_401BeforeValidation() throws Exception {
        // Given / When
        MvcResult result = mvc.perform(post(DEPLOYMENTS + "/").contentType(MediaType.APPLICATION_JSON)
            .content("{}")).andReturn();

        // Then
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    /** Reads the stored defaults row directly (the API only returns masked values). */
    private static final class DeploymentServiceReader {
        private final SQLiteHandler handler;

        DeploymentServiceReader(SQLiteHandler handler) {
            this.handler = handler;
        }

        @SuppressWarnings("unchecked")
        String storedPassword() {
            Map<String, Object> row = handler.get("deployment_default_env", Map.of("id", "default")).orElseThrow();
            return String.valueOf(((Map<String, Object>) row.get("env_json")).get("MARIADB_ROOT_PASSWORD"));
        }
    }
}
