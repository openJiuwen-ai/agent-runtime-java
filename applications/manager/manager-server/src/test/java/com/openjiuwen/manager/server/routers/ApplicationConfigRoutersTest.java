/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.applicationconfig.AuditLogConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.ContentMaskingConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.CronPolicyService;
import com.openjiuwen.manager.server.core.applicationconfig.HubPackageCatalog;
import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRuleService;
import com.openjiuwen.manager.server.core.applicationconfig.LoggingConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.MemoryConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.ModelResponseLanguageDefaultService;
import com.openjiuwen.manager.server.core.applicationconfig.TaskMemoryConfigService;
import com.openjiuwen.manager.server.core.applicationconfig.UserPreferenceDefaultService;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.ApplicationConfigModels;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Port of the REST cases of tests/unit_tests/manager/test_log_masking.py (section 10.3 CRUD), the
 * {@code CronPolicyUpsertRequest} / log masking priority bounds of test_int32_field_bounds.py, plus the HTTP
 * mapping of manager_server/routers/application_config_routers.py (404/400/422 rules, admin guard).
 *
 * <p>Like the Python {@code ManagerApiHarness}, the services run on a SQLite file and the Gateway push is mocked.
 *
 * @since 2026-12-18
 */
class ApplicationConfigRoutersTest {
    private static final String ADMIN = "Bearer manager:admin";
    private static final String CLUSTER = "c1";
    private static final String BASE = "/api/v1/instances/" + CLUSTER;
    private static final long INT32_MAX = 2_147_483_647L;
    private static final ObjectMapper JSON = AuthzRoutersTest.snakeCaseMapper();

    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private Client client;
    private HubPackageCatalog catalog;
    private LogMaskingRule logMaskingRule;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("appconfig.db").toString());
        handler.initDatabase();
        handler.connect();
        List<TableDefinition> defs = new ArrayList<>(AuthzModels.AUTHZ_TABLE_DEFINITIONS);
        defs.addAll(List.of(
                ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF,
                ApplicationConfigModels.CRON_POLICY_TABLE_DEF,
                ApplicationConfigModels.USER_PREFERENCE_DEFAULT_TABLE_DEF,
                ApplicationConfigModels.MODEL_RESPONSE_LANGUAGE_DEFAULT_TABLE_DEF,
                ApplicationConfigModels.LOGGING_CONFIG_TABLE_DEF,
                ApplicationConfigModels.CONTENT_MASKING_CONFIG_TABLE_DEF,
                ApplicationConfigModels.TASK_MEMORY_CONFIG_TABLE_DEF,
                ApplicationConfigModels.MEMORY_CONFIG_TABLE_DEF,
                ApplicationConfigModels.AUDIT_LOG_CONFIG_TABLE_DEF));
        for (TableDefinition def : defs) {
            handler.initTable(def);
        }
        new Service().seedAuthzDefaults(handler);

        client = mock(Client.class);
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("success_flag", true);
        ack.put("result", null);
        ack.put("transport", "http");
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any())).thenReturn(ack);
        ObjectProvider<Clock> clock = new StaticListableBeanFactory(
                Map.of("clock", Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.UTC)))
                .getBeanProvider(Clock.class);
        catalog = mock(HubPackageCatalog.class);
        logMaskingRule = new LogMaskingRule(client, clock);
        ApplicationConfigRouters controller = new ApplicationConfigRouters(
                new AuthGuards(AuthzRoutersTest.fakeJwt(), handler),
                new LogMaskingRuleService(handler, client, clock),
                new LoggingConfigService(handler, client, clock),
                new ContentMaskingConfigService(handler, client, clock),
                new CronPolicyService(handler, client, clock),
                new UserPreferenceDefaultService(handler, client, clock),
                new ModelResponseLanguageDefaultService(handler, client, clock),
                new TaskMemoryConfigService(handler, client, clock),
                new MemoryConfigService(handler, client, clock),
                new AuditLogConfigService(handler, client, clock),
                catalog);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(JSON))
                .build();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private void bootstrapBuiltinRules() {
        logMaskingRule.seedBuiltinLogMaskingRules(handler, CLUSTER);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, String body) {
        return builder.header("Authorization", ADMIN).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder builder) {
        return builder.header("Authorization", ADMIN);
    }

    private JsonNode body(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private Set<String> mdbRuleIds() {
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> row : handler.listRecords("log_masking_rule", Map.of("cluster_id", CLUSTER))) {
            ids.add(String.valueOf(row.get("rule_id")));
        }
        return ids;
    }

    private String createOrderRule() throws Exception {
        MvcResult created = mvc.perform(json(post(BASE + "/log-masking-rules"),
                        "{\"rule_name\": \"Order number\", \"description\": \"REST list filter check\","
                                + " \"pattern\": \"ORD-[0-9]{10,}\", \"replacement\": \"******\", \"priority\": 60,"
                                + " \"enabled\": true}"))
                .andReturn();
        JsonNode data = body(created).get("data");
        assertThat(data.get("source").asText()).isEqualTo("custom");
        return data.get("rule_id").asText();
    }

    @Test
    void anyRoute_withoutToken_returns401() throws Exception {
        // Given / When / Then: the admin guard runs before body validation
        mvc.perform(get(BASE + "/logging")).andExpect(status().isUnauthorized());
        mvc.perform(put(BASE + "/logging").contentType(MediaType.APPLICATION_JSON).content("{\"level\": null}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/package-catalog")).andExpect(status().isUnauthorized());
    }

    @Test
    void listAndGet_afterBootstrap_returnsBuiltinSeeds() throws Exception {
        // Given the built-in seeds
        bootstrapBuiltinRules();

        // When
        JsonNode list = body(mvc.perform(admin(get(BASE + "/log-masking-rules")))
                .andExpect(status().isOk()).andReturn());
        JsonNode enabled = body(mvc.perform(admin(get(BASE + "/log-masking-rules").param("enabled", "true")))
                .andExpect(status().isOk()).andReturn());

        // Then
        assertThat(list.get("code").asInt()).isEqualTo(200);
        Set<String> ruleIds = new HashSet<>();
        list.get("data").get("items").forEach(item -> ruleIds.add(item.get("rule_id").asText()));
        Set<String> builtinIds = new HashSet<>();
        for (Map<String, Object> row : handler.listRecords("log_masking_rule", Map.of("source", "builtin"))) {
            builtinIds.add(String.valueOf(row.get("rule_id")));
        }
        assertThat(ruleIds).contains("builtin_email").containsAll(builtinIds);
        Set<String> enabledIds = new HashSet<>();
        enabled.get("data").get("items").forEach(item -> enabledIds.add(item.get("rule_id").asText()));
        assertThat(enabledIds).contains("builtin_email");
        mvc.perform(admin(get(BASE + "/log-masking-rules/builtin_email")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rule_id").value("builtin_email"))
                .andExpect(jsonPath("$.data.with_fingerprint").value(false));
    }

    @Test
    void create_customRule_generatesUuidAndSourceCustom() throws Exception {
        // Given
        bootstrapBuiltinRules();

        // When
        String ruleId = createOrderRule();

        // Then
        assertThat(ruleId).hasSizeGreaterThanOrEqualTo(8);
    }

    @Test
    void create_invalidPattern_returns400WithoutNewRow() throws Exception {
        // Given
        bootstrapBuiltinRules();
        Set<String> before = mdbRuleIds();

        // When / Then
        mvc.perform(json(post(BASE + "/log-masking-rules"), "{\"rule_name\": \"bad\", \"pattern\": \"(\","
                        + " \"enabled\": true}"))
                .andExpect(status().isBadRequest());
        assertThat(mdbRuleIds()).isEqualTo(before);
    }

    @Test
    void patch_customRuleAndBuiltinEmail_updatesFields() throws Exception {
        // Given
        bootstrapBuiltinRules();
        String ruleId = createOrderRule();

        // When / Then
        mvc.perform(json(patch(BASE + "/log-masking-rules/" + ruleId),
                        "{\"enabled\": true, \"replacement\": \"REDACT\", \"priority\": 120}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replacement").value("REDACT"))
                .andExpect(jsonPath("$.data.priority").value(120));
        mvc.perform(json(patch(BASE + "/log-masking-rules/builtin_email"), "{\"enabled\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));
        mvc.perform(json(patch(BASE + "/log-masking-rules/missing-rule"), "{\"enabled\": false}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("log masking rule not found"));
    }

    @Test
    void delete_thenGet_returns404() throws Exception {
        // Given
        bootstrapBuiltinRules();
        String ruleId = createOrderRule();

        // When / Then
        mvc.perform(admin(delete(BASE + "/log-masking-rules/" + ruleId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"));
        mvc.perform(admin(get(BASE + "/log-masking-rules/" + ruleId)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("log masking rule not found"));
        mvc.perform(admin(delete(BASE + "/log-masking-rules/" + ruleId)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("log masking rule not found"));
    }

    @Test
    void list_searchSourceAndSort_handledByBackend() throws Exception {
        // Given
        bootstrapBuiltinRules();
        createOrderRule();

        // When / Then: source filter
        JsonNode builtin = body(mvc.perform(admin(get(BASE + "/log-masking-rules").param("source", "builtin")))
                .andExpect(status().isOk()).andReturn()).get("data").get("items");
        assertThat(builtin).isNotEmpty();
        builtin.forEach(item -> assertThat(item.get("source").asText()).isEqualTo("builtin"));
        JsonNode custom = body(mvc.perform(admin(get(BASE + "/log-masking-rules").param("source", "custom")))
                .andExpect(status().isOk()).andReturn()).get("data").get("items");
        assertThat(custom).isNotEmpty();
        custom.forEach(item -> assertThat(item.get("source").asText()).isEqualTo("custom"));

        // search on name and on priority
        JsonNode search = body(mvc.perform(admin(get(BASE + "/log-masking-rules").param("search", "order number")))
                .andExpect(status().isOk()).andReturn()).get("data").get("items");
        assertThat(search).hasSize(1);
        assertThat(search.get(0).get("rule_name").asText()).isEqualTo("Order number");
        JsonNode byPriority = body(mvc.perform(admin(get(BASE + "/log-masking-rules").param("search", "60")))
                .andExpect(status().isOk()).andReturn()).get("data").get("items");
        List<String> priorityNames = new ArrayList<>();
        byPriority.forEach(item -> priorityNames.add(item.get("rule_name").asText()));
        assertThat(priorityNames).contains("Order number");

        // sort
        JsonNode sorted = body(mvc.perform(admin(get(BASE + "/log-masking-rules")
                        .param("sort_by", "rule_name").param("sort_order", "asc")))
                .andExpect(status().isOk()).andReturn()).get("data").get("items");
        List<String> names = new ArrayList<>();
        sorted.forEach(item -> names.add(item.get("rule_name").asText()));
        List<String> expected = new ArrayList<>(names);
        expected.sort(Comparator.comparing(name -> name.toLowerCase(Locale.ROOT)));
        assertThat(names).isEqualTo(expected);
    }

    @Test
    void createAndPatch_priorityOutOfInt32Range_returns422() throws Exception {
        // Given / When / Then
        mvc.perform(json(post(BASE + "/log-masking-rules"),
                        "{\"rule_name\": \"r\", \"pattern\": \"a\", \"priority\": " + (INT32_MAX + 1) + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail[0].loc[-1]").value("priority"));
        mvc.perform(json(patch(BASE + "/log-masking-rules/builtin_email"),
                        "{\"priority\": " + (-INT32_MAX - 2) + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail[0].loc[-1]").value("priority"));
    }

    @Test
    void cronPolicy_maxJobsBounds_rejectsAboveInt32Max() throws Exception {
        // Given / When / Then
        mvc.perform(json(put(BASE + "/cron-policy"), "{\"max_jobs_per_user\": " + (INT32_MAX + 1) + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail[0].loc[-1]").value("max_jobs_per_user"));
        mvc.perform(json(put(BASE + "/cron-policy"), "{\"max_jobs_per_user\": -1}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/cron-policy"), "{\"max_jobs_per_user\": " + INT32_MAX + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.max_jobs_per_user").value(INT32_MAX));
        mvc.perform(admin(get(BASE + "/cron-policy")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cluster_id").value(CLUSTER));
    }

    @Test
    void getRoutes_missingConfig_return404WithPythonDetail() throws Exception {
        // Given an empty database
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("/logging", "logging config not found");
        expected.put("/content-masking", "content masking config not found");
        expected.put("/cron-policy", "cron policy not found");
        expected.put("/user-preference-default", "user preference default not found");
        expected.put("/model-response-language-default", "model response language default not found");
        expected.put("/task-memory", "task_memory config not found");
        expected.put("/memory", "memory config not found");
        expected.put("/audit-log", "audit log config not found");

        // When / Then
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            mvc.perform(admin(get(BASE + entry.getKey())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.detail").value(entry.getValue()));
        }
        mvc.perform(admin(delete(BASE + "/memory")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("memory config not found"));
    }

    @Test
    void logging_putThenGet_normalisesLevels() throws Exception {
        // Given / When
        mvc.perform(json(put(BASE + "/logging"), "{\"console_level\": \"error\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.level").value("INFO"))
                .andExpect(jsonPath("$.data.console_level").value("ERROR"));

        // Then invalid levels are 400 and explicit null on a non-nullable field is 422
        mvc.perform(json(put(BASE + "/logging"), "{\"level\": \"loud\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("invalid level: 'loud' (valid: ['CRITICAL', 'DEBUG', "
                        + "'ERROR', 'INFO', 'NOTSET', 'WARNING'])"));
        mvc.perform(json(put(BASE + "/logging"), "{\"level\": null}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/logging"), "{\"level\": \"" + "x".repeat(17) + "\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void taskMemory_nullEnabled_returns422AndMissingFieldsTakeDefaults() throws Exception {
        // Given / When / Then
        mvc.perform(json(put(BASE + "/task-memory"), "{\"enabled\": null}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/task-memory"), "{\"llm_model\": null}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/task-memory"), "{\"retrieval_algo\": null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.llm_model").value(""))
                .andExpect(jsonPath("$.data.retrieval_algo").value(""));
        mvc.perform(admin(delete(BASE + "/task-memory"))).andExpect(status().isOk());
    }

    @Test
    void contentMasking_putStripsRulesAndRejectsNullRules() throws Exception {
        // Given / When / Then
        mvc.perform(json(put(BASE + "/content-masking"),
                        "{\"enabled\": true, \"rules\": [{\"title\": \" Phone \", \"pattern\": \" \\\\d{11} \"}],"
                                + " \"unknown\": 1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.rules[0].title").value("Phone"))
                .andExpect(jsonPath("$.data.rules[0].pattern").value("\\d{11}"));
        mvc.perform(json(put(BASE + "/content-masking"), "{\"rules\": null}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/content-masking"), "{\"rules\": [{\"title\": \"  \", \"pattern\": \"a\"}]}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/content-masking"), "{\"enabled\": null}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void contentMasking_missingKeys_takePythonDefaults() throws Exception {
        // Given a body without "enabled" / "rules" (missing keys, not explicit nulls)
        // When / Then the pydantic defaults apply: enabled=false, rules=[]
        mvc.perform(json(put(BASE + "/content-masking"), "{\"rules\": [{\"title\": \"t\", \"pattern\": \"p\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.rules[0].title").value("t"));
        mvc.perform(json(put(BASE + "/content-masking"), "{\"enabled\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.rules").isEmpty());
    }

    @Test
    void userPreferenceDefault_extrasUnsetVersusNull_passedThrough() throws Exception {
        // Given / When
        mvc.perform(json(put(BASE + "/user-preference-default"),
                        "{\"preferred_language\": \"zh\", \"extras\": {\"ui\": \"compact\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.extras.ui").value("compact"));
        mvc.perform(json(put(BASE + "/user-preference-default"), "{\"preferred_language\": \"en\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.preferred_language").value("en"))
                .andExpect(jsonPath("$.data.extras.ui").value("compact"));

        // Then an explicit null clears the extras and a bad language is 400
        mvc.perform(json(put(BASE + "/user-preference-default"), "{\"preferred_language\": \"en\", \"extras\": null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.extras").doesNotExist());
        mvc.perform(json(put(BASE + "/user-preference-default"), "{\"preferred_language\": \"fr\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("preferred_language must be zh or en"));
    }

    @Test
    void auditLog_extraField_returns422() throws Exception {
        // Given / When / Then: extra="forbid"
        mvc.perform(json(put(BASE + "/audit-log"), "{\"format\": {}, \"service\": \"gateway\"}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(json(put(BASE + "/audit-log"), "{\"otel\": {}}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void memory_invalidEngine_returns400() throws Exception {
        // Given / When / Then
        mvc.perform(json(put(BASE + "/memory"), "{\"body\": {\"engine\": \"redis\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("invalid memory.engine: 'redis'"));
        mvc.perform(json(put(BASE + "/memory"), "{\"body\": {\"engine\": \"builtin\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.body.engine").value("builtin"))
                .andExpect(jsonPath("$.data.revision").value(1));
    }

    @Test
    void packageCatalog_delegatesToHubCatalog() throws Exception {
        // Given
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", List.of());
        data.put("error", "catalog unavailable");
        when(catalog.fetchPlatformPackageCatalog()).thenReturn(data);

        // When / Then
        mvc.perform(admin(get("/api/v1/package-catalog")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.error").value("catalog unavailable"));
        verify(catalog).fetchPlatformPackageCatalog();
    }

    @Test
    void modelResponseLanguageDefault_putGatewayFailure_returns400() throws Exception {
        // Given a failing Gateway push
        when(client.gatewayRequest(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("gateway endpoint missing"));

        // When / Then
        mvc.perform(json(put(BASE + "/model-response-language-default"), "{\"model_response_language\": \"zh\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("failed to sync to gateway: gateway endpoint missing"));
        mvc.perform(admin(get(BASE + "/model-response-language-default"))).andExpect(status().isNotFound());
    }
}
