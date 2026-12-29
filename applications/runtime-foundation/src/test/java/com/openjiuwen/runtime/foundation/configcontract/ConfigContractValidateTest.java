/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Port of foundation/tests/unit_tests/test_config_contract_validate.py (config contract validation shared by
 * Manager / Runtime, issue #203).
 *
 * @since 2026-12-18
 */
class ConfigContractValidateTest {
    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private static Map<String, Object> mainContainer(Object... overrides) {
        Map<String, Object> container = map("container_id", "c-main", "name", "agent", "image", "agentserver:1.0");
        container.putAll(map(overrides));
        return container;
    }

    private static Map<String, Object> payload(Map<String, Object> container, Map<String, Object> template) {
        Map<String, Object> tpl = template != null ? template : map("template_id", "tpl-1", "main_container_id",
                "c-main");
        return map("containers", new ArrayList<>(List.of(container)), "templates", new ArrayList<>(List.of(tpl)),
                "scopes", new ArrayList<>());
    }

    @Test
    void validateServiceConfigPayload_validPayload_returnsNoErrors() {
        // Given
        Map<String, Object> body = payload(
                mainContainer("volumeMounts", List.of(map("name", "data", "mountPath", "/data"))),
                map("template_id", "tpl-1", "main_container_id", "c-main",
                        "volumes", List.of(map("name", "data", "hostPath", map("path", "/tmp/data")))));

        // When / Then
        assertThat(Validate.validateServiceConfigPayload(body)).isEmpty();
    }

    @Test
    void validateServiceConfigPayload_undefinedVolumeMount_reportsTemplatePath() {
        // Given: the container mounts a volume the template does not define (issue #203 regression)
        Map<String, Object> body = payload(
                mainContainer("volumeMounts", List.of(map("name", "data", "mountPath", "/data"))), null);

        // When
        List<Map<String, String>> errors = Validate.validateServiceConfigPayload(body);

        // Then
        assertThat(Validate.formatValidationErrors(errors)).contains("not defined in the template volumes");
        assertThat(errors).anySatisfy(item -> assertThat(item.get("path")).startsWith("templates["));
    }

    @Test
    void validateServiceConfigPayload_multipleProblems_aggregatesErrors() {
        // Given
        Map<String, Object> body = payload(
                mainContainer("env", List.of(map("name", "A", "value", "1"), map("name", "A", "value", "2"))),
                map("template_id", "tpl-1", "main_container_id", "c-main", "scope_concurrency", 0));

        // When
        List<Map<String, String>> errors = Validate.validateServiceConfigPayload(body);
        String text = Validate.formatValidationErrors(errors);

        // Then
        assertThat(text).contains("duplicates an earlier env entry");
        assertThat(text).contains("policy fields invalid");
        assertThat(errors.size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void validateServiceConfigPayload_legacyInlineTemplateKeys_areRejected() {
        // Given
        Map<String, Object> body = payload(mainContainer(),
                map("template_id", "tpl-1", "main_container_id", "c-main", "agent_image", "legacy:1"));

        // When
        List<Map<String, String>> errors = Validate.validateServiceConfigPayload(body);

        // Then
        assertThat(errors).anySatisfy(item -> assertThat(item.get("message")).contains("mixes container references"));
    }

    @Test
    void setErrorFactory_customType_switchesRaisedException() {
        // Given
        Errors.setErrorFactory(BoomException.class, BoomException::new);
        try {
            // When / Then
            assertThatThrownBy(() -> ContainerSpec.parseContainerSpec(map(), "containers[0]", Containers.MAIN_ROLE))
                    .isInstanceOf(BoomException.class);
        } finally {
            Errors.resetErrorFactory();
        }
    }

    @Test
    void parseContainerSpec_unknownWireKey_reportsPythonStyleMessage() {
        // Given
        Map<String, Object> wire = mainContainer("bogus", 1);

        // When / Then
        assertThatThrownBy(() -> ContainerSpec.parseContainerSpec(wire, "containers[0]", Containers.MAIN_ROLE))
                .isInstanceOf(ConfigContractError.class)
                .hasMessage("containers[0] unknown keys ['bogus']; allowed: ['args', 'command', 'container_id', "
                        + "'env', 'envFrom', 'image', 'imagePullPolicy', 'name', 'ports', 'readinessProbe', "
                        + "'resources', 'restartPolicy', 'securityContext', 'volumeMounts']");
    }

    @Test
    void templateSplitKwargs_initSidecars_keepOrderAndSplitFromSidecars() {
        // Given
        Map<String, Map<String, Object>> containers = new LinkedHashMap<>();
        containers.put("c-main", ContainerSpec.parseContainerSpec(mainContainer(), "c0", Containers.MAIN_ROLE));
        containers.put("c-b", ContainerSpec.parseContainerSpec(map("container_id", "c-b", "name", "zeta",
                "image", "b:1", "restartPolicy", "Always"), "c1", Containers.SIDECAR_ROLE));
        containers.put("c-a", ContainerSpec.parseContainerSpec(map("container_id", "c-a", "name", "alpha",
                "image", "a:1"), "c2", Containers.SIDECAR_ROLE));
        containers.put("c-n", ContainerSpec.parseContainerSpec(map("container_id", "c-n", "name", "normal",
                "image", "n:1"), "c3", Containers.SIDECAR_ROLE));
        Map<String, Object> template = map("template_id", "t1", "main_container_id", "c-main",
                "sidecar_container_ids", List.of("c-b", "c-a", "c-n"),
                "init_sidecar_container_ids", List.of("c-b", "c-a"),
                "ready_timeout", "30", "nodeName", "");

        // When
        TemplateSpec.TemplateSplit split = TemplateSpec.templateSplitKwargs("t1", template, containers);

        // Then
        Map<String, Object> kwargs = split.kwargs();
        assertThat(kwargs.get("ready_timeout")).isEqualTo(30);
        assertThat(kwargs.get("node_name")).isNull();
        assertThat(names(kwargs.get("init_sidecars"))).containsExactly("zeta", "alpha");
        assertThat(names(kwargs.get("sidecars"))).containsExactly("normal");
    }

    private static List<Object> names(Object containers) {
        List<Object> out = new ArrayList<>();
        for (Object sc : (List<?>) containers) {
            out.add(((Map<?, ?>) sc).get("name"));
        }
        return out;
    }

    /** Custom error type injected through the factory. */
    static final class BoomException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BoomException(String message) {
            super(message);
        }
    }
}
