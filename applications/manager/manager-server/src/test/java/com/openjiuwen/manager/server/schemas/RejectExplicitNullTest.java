/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidNullException;
import com.openjiuwen.manager.server.App;
import com.openjiuwen.manager.server.routers.ExportResourcesBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * Tests for {@link RejectExplicitNull} on the request records: pydantic fields with a default reject an explicit
 * JSON {@code null} (422) and take the default only when the key is absent.
 *
 * @since 2026-12-18
 */
class RejectExplicitNullTest {
    private static final ObjectMapper MAPPER = appMapper();

    private static final String MATCH = "\"match_exprs\": [[]], \"resource_name\": \"r\"";

    private static ObjectMapper appMapper() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new App().managerJacksonCustomizer().customize(builder);
        return builder.build();
    }

    /** Model, required JSON members, and the defaulted fields that must reject an explicit null. */
    private record Case(Class<?> type, String required, List<String> defaulted) {
    }

    private static List<Case> cases() {
        return List.of(
            new Case(DeploymentCreateBody.class, "\"namespace\": \"ns\", \"cluster_name\": \"c\"",
                List.of("action", "deploy_mode", "env")),
            new Case(LinkBindingCreateBody.class, "\"mtls_binding_id\": \"b\", \"mtls_binding_epoch\": 1, "
                + "\"mtls_gateway_endpoint\": \"g\", \"mtls_runtime_endpoint\": \"r\", "
                + "\"manager_cert_fingerprint\": \"f\", \"gateway_cert_fingerprint\": \"f\", "
                + "\"runtime_cert_fingerprint\": \"f\", \"agentserver_cert_fingerprint\": \"f\", "
                + "\"trust_bundle_ref\": \"t\"", List.of("updated_by")),
            new Case(LogMaskingRuleCreateBody.class, "\"rule_name\": \"r\", \"pattern\": \"p\"",
                List.of("priority", "with_fingerprint", "enabled")),
            new Case(InstanceBindBody.class, "\"ids\": [\"u1\"]", List.of("login_policy", "enabled")),
            new Case(InstanceGrantUpdateBody.class, "", List.of("clear_expires_at")),
            new Case(CreateInstanceBody.class,
                "\"cluster_name\": \"c\", \"gateway_host\": \"g\", \"runtime_host\": \"r\"",
                List.of("namespace", "space_id", "created_by")),
            new Case(UserConsoleExpandSubmitBody.class, "\"cluster_id\": \"c\", \"bot_id\": \"b\", "
                + "\"requested_limit_bytes\": 1, \"reason\": \"r\", \"approver_id\": \"a\"", List.of("group_id")),
            new Case(WorkspaceQuotaPolicyCreateBody.class, "\"policy_name\": \"p\", \"limit_bytes\": 1",
                List.of("priority", "soft_percent", "hard_percent")),
            new Case(TeamQuotaPolicyUpsertBody.class, "", List.of("policy_name", "priority", "max_teams_per_user",
                "max_teammates_per_team", "max_teams_per_org", "enabled")),
            new Case(TeamSwarmflowPolicyUpsertBody.class, "", List.of("policy_name", "priority", "enabled")),
            new Case(CreateInstanceAgentResourceBody.class, "\"ref_template_id\": \"t\", " + MATCH,
                List.of("enabled")),
            new Case(UpdateInstanceAgentResourceBody.class, MATCH, List.of("enabled")),
            new Case(CreateInstanceServiceResourceBody.class, "\"ref_template_id\": \"t\", " + MATCH,
                List.of("priority", "enabled")),
            new Case(UpdateInstanceServiceResourceBody.class, MATCH, List.of("priority", "enabled")),
            new Case(RoleCreateBody.class, "\"role_id\": \"r\", \"name\": \"n\"", List.of("scope", "permission_ids")),
            new Case(RoleUsersBody.class, "", List.of("user_ids")));
    }

    private static String json(String required, String extra) {
        if (required.isEmpty()) {
            return "{" + extra + "}";
        }
        return extra.isEmpty() ? "{" + required + "}" : "{" + required + ", " + extra + "}";
    }

    @Test
    void deserialize_explicitNullOnDefaultedField_rejected() {
        for (Case item : cases()) {
            for (String field : item.defaulted()) {
                // Given: the defaulted field is sent as an explicit null
                String payload = json(item.required(), "\"" + field + "\": null");

                // When / Then: InvalidNullException at the field (pydantic *_type / literal_error 422)
                assertThatThrownBy(() -> MAPPER.readValue(payload, item.type()))
                    .as(item.type().getSimpleName() + "." + field)
                    .isInstanceOf(InvalidNullException.class)
                    .satisfies(exc -> assertThat(((InvalidNullException) exc).getPath().get(0).getFieldName())
                        .isEqualTo(field));
            }
        }
    }

    @Test
    void deserialize_absentDefaultedFields_takeDefaults() throws Exception {
        // Given / When: only the required members are sent
        TeamQuotaPolicyUpsertBody team = MAPPER.readValue("{}", TeamQuotaPolicyUpsertBody.class);
        DeploymentCreateBody deployment = MAPPER.readValue("{\"namespace\": \"ns\", \"cluster_name\": \"c\"}",
            DeploymentCreateBody.class);
        RoleCreateBody role = MAPPER.readValue("{\"role_id\": \"r\", \"name\": \"n\"}", RoleCreateBody.class);
        CreateInstanceServiceResourceBody resource = MAPPER.readValue(
            json("\"ref_template_id\": \"t\", " + MATCH, ""), CreateInstanceServiceResourceBody.class);

        // Then: the pydantic defaults apply
        assertThat(team.policyName()).isEqualTo("team-quota");
        assertThat(team.priority()).isZero();
        assertThat(team.maxTeamsPerUser()).isEqualTo(5);
        assertThat(team.enabled()).isTrue();
        assertThat(deployment.action()).isEqualTo("up");
        assertThat(deployment.deployMode()).isEqualTo("full");
        assertThat(deployment.env()).isEmpty();
        assertThat(role.scope()).isEqualTo("admin");
        assertThat(role.permissionIds()).isEmpty();
        assertThat(resource.priority()).isZero();
        assertThat(resource.enabled()).isTrue();
    }

    @Test
    void deserialize_explicitValues_kept() throws Exception {
        // Given
        String payload = "{\"priority\": 7, \"enabled\": false, \"policy_name\": \"x\"}";

        // When
        TeamSwarmflowPolicyUpsertBody body = MAPPER.readValue(payload, TeamSwarmflowPolicyUpsertBody.class);

        // Then
        assertThat(body.priority()).isEqualTo(7);
        assertThat(body.enabled()).isFalse();
        assertThat(body.policyName()).isEqualTo("x");
    }

    @Test
    void deserialize_nullItemInStringList_rejected() {
        // Given: list[str] / dict[str, str] reject null items (string_type)
        Map<Class<?>, String> payloads = new LinkedHashMap<>();
        payloads.put(ExportResourcesBody.class, "{\"resource_ids\": [\"a\", null]}");
        payloads.put(InstanceBindBody.class, "{\"ids\": [null]}");
        payloads.put(InstanceUnbindBody.class, "{\"ids\": [null]}");
        payloads.put(RoleUpdateBody.class, "{\"permission_ids\": [null]}");
        payloads.put(RoleUserAssignBody.class, "{\"user_ids\": [null]}");
        payloads.put(DeploymentDefaultsUpdateBody.class, "{\"env\": {\"A\": null}}");
        payloads.put(DeploymentCreateBody.class,
            "{\"namespace\": \"n\", \"cluster_name\": \"c\", \"env\": {\"A\": null}}");

        for (Map.Entry<Class<?>, String> entry : payloads.entrySet()) {
            // When / Then
            assertThatThrownBy(() -> MAPPER.readValue(entry.getValue(), entry.getKey()))
                .as(entry.getKey().getSimpleName())
                .isInstanceOf(InvalidNullException.class)
                .satisfies(exc -> assertThat(((InvalidNullException) exc).getTargetType()).isEqualTo(String.class));
        }
    }

    @Test
    void deserialize_optionalFieldExplicitNull_accepted() throws Exception {
        // Given: Optional fields (`str | None = None`) still accept null
        String payload = "{\"ids\": [\"u\"], \"expires_at\": null}";

        // When
        InstanceBindBody body = MAPPER.readValue(payload, InstanceBindBody.class);

        // Then
        assertThat(body.expiresAt()).isNull();
        assertThat(body.enabled()).isTrue();
    }
}
