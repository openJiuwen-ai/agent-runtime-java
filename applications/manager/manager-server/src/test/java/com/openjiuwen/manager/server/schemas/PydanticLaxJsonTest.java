/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.openjiuwen.manager.server.App;
import com.openjiuwen.manager.server.routers.ExportResourcesBody;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * Tests for {@link PydanticLaxJson} through the application {@code ObjectMapper} ({@code App} customizer).
 *
 * @since 2026-12-18
 */
class PydanticLaxJsonTest {
    private static final ObjectMapper MAPPER = appMapper();

    private static ObjectMapper appMapper() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new App().managerJacksonCustomizer().customize(builder);
        return builder.build();
    }

    @Test
    void configure_numberIntoStringField_rejectedAsStringType() {
        // Given: pydantic v2 `agent_name: str` refuses JSON numbers and booleans
        String[] payloads = {"{\"agent_name\": 123}", "{\"agent_name\": 1.5}", "{\"agent_name\": true}"};

        for (String payload : payloads) {
            // When / Then: Jackson no longer turns them into "123" / "1.5" / "true"
            assertThatThrownBy(() -> MAPPER.readValue(payload, AgentDefinitionRenameBody.class))
                .isInstanceOf(InvalidFormatException.class)
                .satisfies(exc -> assertThat(((InvalidFormatException) exc).getTargetType()).isEqualTo(String.class));
        }
    }

    @Test
    void configure_numberIntoOptionalStringAndSetterBody_rejected() {
        // Given: ApprovalActionBody.comment is `str | None`; SkillUploadSubmitBody binds through setters
        String approval = "{\"action\": \"approve\", \"comment\": 5}";
        String upload = "{\"cluster_id\": 123, \"bot_id\": \"b\", \"reason\": \"r\", \"approver_id\": \"a\","
            + " \"package_info\": {}}";

        // When / Then
        assertThatThrownBy(() -> MAPPER.readValue(approval, ApprovalActionBody.class))
            .isInstanceOf(InvalidFormatException.class);
        assertThatThrownBy(() -> MAPPER.readValue(upload, SkillUploadSubmitBody.class))
            .isInstanceOf(InvalidFormatException.class);
    }

    @Test
    void configure_numberInListOfStrings_rejectedAtItemPath() {
        // Given: ExportResourcesBody.resource_ids is list[str]
        String payload = "{\"resource_ids\": [\"a\", 1]}";

        // When / Then
        assertThatThrownBy(() -> MAPPER.readValue(payload, ExportResourcesBody.class))
            .isInstanceOf(InvalidFormatException.class)
            .satisfies(exc -> {
                InvalidFormatException invalid = (InvalidFormatException) exc;
                assertThat(invalid.getTargetType()).isEqualTo(String.class);
                assertThat(invalid.getPath()).hasSize(2);
                assertThat(invalid.getPath().get(0).getFieldName()).isEqualTo("resource_ids");
                assertThat(invalid.getPath().get(1).getIndex()).isEqualTo(1);
            });
    }

    @Test
    void configure_numberInStringMapValue_rejected() {
        // Given: DeploymentDefaultsUpdateBody.env is dict[str, str]
        String payload = "{\"env\": {\"REPLICAS\": 2}}";

        // When / Then
        assertThatThrownBy(() -> MAPPER.readValue(payload, DeploymentDefaultsUpdateBody.class))
            .isInstanceOf(InvalidFormatException.class);
    }

    @Test
    void configure_freeFormMap_keepsNumbersAndBooleans() throws Exception {
        // Given: dict[str, Any] fields are free-form
        String payload = "{\"cluster_name\": \"c\", \"gateway_host\": \"g\", \"runtime_host\": \"r\","
            + " \"data\": {\"n\": 1, \"b\": true}}";

        // When
        CreateInstanceBody body = MAPPER.readValue(payload, CreateInstanceBody.class);

        // Then
        assertThat(body.data()).containsEntry("n", 1).containsEntry("b", true);
    }

    @Test
    void configure_integerFromLaxInputs_acceptedLikePydantic() throws Exception {
        // Given: pydantic lax int accepts "12", " 12 ", "12.000", 12.0 and booleans
        Map<String, Integer> cases = Map.of(
            "\"12\"", 12, "\" 12 \"", 12, "\"12.000\"", 12, "12.0", 12, "true", 1, "false", 0, "\"-3\"", -3);

        for (Map.Entry<String, Integer> entry : cases.entrySet()) {
            // When
            WorkspaceQuotaPolicyCreateBody body = MAPPER.readValue(
                "{\"policy_name\": \"p\", \"limit_bytes\": 1, \"priority\": " + entry.getKey() + "}",
                WorkspaceQuotaPolicyCreateBody.class);

            // Then
            assertThat(body.priority()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void configure_integerFromInvalidInputs_rejected() {
        // Given: pydantic rejects fractional floats (int_from_float), empty and non-numeric strings (int_parsing)
        List<String> values = List.of("12.5", "\"\"", "\"abc\"", "\"12.5\"", "[1]", "{}");

        for (String value : values) {
            // When / Then: Jackson used to truncate 12.5 to 12 and turn "" into null (default 0)
            assertThatThrownBy(() -> MAPPER.readValue(
                "{\"policy_name\": \"p\", \"limit_bytes\": 1, \"priority\": " + value + "}",
                WorkspaceQuotaPolicyCreateBody.class))
                .as(value)
                .isInstanceOf(MismatchedInputException.class)
                .satisfies(exc -> assertThat(((MismatchedInputException) exc).getTargetType())
                    .isEqualTo(Integer.class));
        }
    }

    @Test
    void configure_longFromLaxInputs_acceptedAndFractionRejected() throws Exception {
        // Given
        String accepted = "{\"policy_name\": \"p\", \"limit_bytes\": \"1024\"}";
        String rejected = "{\"policy_name\": \"p\", \"limit_bytes\": 1.5}";

        // When
        WorkspaceQuotaPolicyCreateBody body = MAPPER.readValue(accepted, WorkspaceQuotaPolicyCreateBody.class);

        // Then
        assertThat(body.limitBytes()).isEqualTo(1024L);
        assertThatThrownBy(() -> MAPPER.readValue(rejected, WorkspaceQuotaPolicyCreateBody.class))
            .isInstanceOf(InvalidFormatException.class);
    }

    @Test
    void configure_booleanFromLaxInputs_acceptedLikePydantic() throws Exception {
        // Given: pydantic str_as_bool / int 0-1
        Map<String, Boolean> cases = Map.of("\"yes\"", true, "\"OFF\"", false, "\"t\"", true, "\"0\"", false,
            "1", true, "0", false, "1.0", true, "\"True\"", true);

        for (Map.Entry<String, Boolean> entry : cases.entrySet()) {
            // When
            InstanceGrantUpdateBody body = MAPPER.readValue("{\"enabled\": " + entry.getKey() + "}",
                InstanceGrantUpdateBody.class);

            // Then
            assertThat(body.enabled()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void configure_booleanFromInvalidInputs_rejected() {
        // Given: 2, "" and "maybe" are bool_parsing errors in pydantic (Jackson accepted 2 as true, "" as null)
        List<String> values = List.of("2", "\"\"", "\"maybe\"", "\" true\"");

        for (String value : values) {
            // When / Then
            assertThatThrownBy(() -> MAPPER.readValue("{\"enabled\": " + value + "}", InstanceGrantUpdateBody.class))
                .as(value)
                .isInstanceOf(InvalidFormatException.class)
                .satisfies(exc -> assertThat(((InvalidFormatException) exc).getTargetType())
                    .isEqualTo(Boolean.class));
        }
    }

    @Test
    void configure_emptyStringIntoList_rejected() {
        // Given: pydantic list[str] refuses "" (list_type)
        String payload = "{\"ids\": \"\"}";

        // When / Then
        assertThatThrownBy(() -> MAPPER.readValue(payload, InstanceUnbindBody.class))
            .isInstanceOf(MismatchedInputException.class);
    }
}
