/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.BUSY;
import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.CLUSTER_ID;
import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.DEMO_AGENT_IMAGE;
import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.DEMO_MAIN_CID;
import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.schemas.ServiceConfigContainerCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateUpdateBody;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of the runtime template cases of tests/unit_tests/manager/test_template_save_after_runtime_accept.py
 * (issue #7170: the Manager stores a runtime template only after every online Runtime accepted the target state),
 * run against {@link ServiceConfigTemplateService} instead of the router (a Python 400 with
 * {@code detail = str(ValueError)} is the {@link IllegalArgumentException} message here), plus service-level checks
 * of service_config_template.py (binding validation, Out projection, search, delete guard).
 *
 * @since 2026-12-18
 */
class ServiceConfigTemplateServiceTest {
    @TempDir
    Path tmp;

    private RuntimeSyncHarness h;

    @BeforeEach
    void setUp() {
        h = new RuntimeSyncHarness(tmp);
    }

    @AfterEach
    void tearDown() {
        h.close();
    }

    private static ServiceConfigTemplateUpdateBody patch(Map<String, Object> body) {
        return ServiceConfigTemplateUpdateBody.modelValidate(body);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstTemplate(Map<String, Object> rawdata) {
        return (Map<String, Object>) ((List<Object>) rawdata.get("templates")).get(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void update_runtimeAcceptsOrRejects_storedOnlyAfterAccept(boolean reject) {
        // Given: Python test_service_template_saved_only_after_runtime_accepts
        String templateId = h.boundOnlineCluster();
        h.reject(reject);

        // When
        Runnable call = () -> h.templates.update(templateId, patch(map("min_idle_pods", 7)));
        if (reject) {
            assertThatThrownBy(call::run).isInstanceOf(IllegalArgumentException.class).hasMessage(BUSY);
        } else {
            call.run();
        }

        // Then: the pushed target state carries the new value either way
        assertThat(firstTemplate(h.rawdata()).get("min_idle_pods")).isEqualTo(7);
        Map<String, Object> stored = h.storedTemplate(templateId);
        assertThat(((Number) stored.get("min_idle_pods")).intValue()).isEqualTo(reject ? 2 : 7);
    }

    @Test
    void updateServiceTemplateOnReferencingRuntimes_nullOverride_raisesWithoutPush() {
        // Given: Python test_template_override_is_required (the missing-kwarg TypeError has no Java equivalent)
        String templateId = h.boundOnlineCluster();
        h.reject(false);

        // When / Then
        assertThatThrownBy(() -> h.pushTemplateToRuntime.updateServiceTemplateOnReferencingRuntimes(h.handler,
                templateId, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template_override is required");
        assertThat(h.calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @SuppressWarnings("unchecked")
    void update_inlineContainerWires_storedOnlyAfterRuntimeAccepts(boolean reject) {
        // Given: Python test_inline_container_wires_saved_only_after_runtime_accepts
        String templateId = h.boundOnlineCluster();
        h.reject(reject);
        Map<String, Object> inline = map("container_id", DEMO_MAIN_CID, "name", "agent-server",
                "image", "example/agent:inline", "imagePullPolicy", "IfNotPresent",
                "ports", List.of(map("name", "sse", "containerPort", 8080)));
        Map<String, Object> body = map("data", map("config_sync", map("containers", List.of(inline))));

        // When
        Runnable call = () -> h.templates.update(templateId, patch(body));
        if (reject) {
            assertThatThrownBy(call::run).isInstanceOf(IllegalArgumentException.class);
        } else {
            call.run();
        }

        // Then: the push uses the inline target state, never the stored image, and no internal data leaks
        Map<String, Map<String, Object>> pushed = RuntimeSyncHarness.byContainerId(h.rawdata());
        assertThat(pushed.get(DEMO_MAIN_CID).get("image")).isEqualTo("example/agent:inline");
        assertThat(pushed.get(DEMO_MAIN_CID)).doesNotContainKey("data");
        Map<String, Object> stored = h.storedContainer(DEMO_MAIN_CID);
        Map<String, Object> storedTemplate = h.storedTemplate(templateId);
        if (reject) {
            assertThat(stored.get("image")).isEqualTo(DEMO_AGENT_IMAGE);
            assertThat((Map<String, Object>) storedTemplate.get("data")).isEqualTo(map("demo", "s1"));
        } else {
            assertThat(stored.get("image")).isEqualTo("example/agent:inline");
            // The containers were stripped from data, the same as before the change.
            assertThat(storedTemplate.get("data")).isNull();
        }
    }

    @Test
    void update_secondInstanceRejects_namesAlreadySwitchedInstances() {
        // Given: Python test_partial_apply_names_already_switched_instances
        String templateId = h.boundOnlineCluster();
        String second = "cluster-ut-2";
        h.addOnlineInstance(second, "ut-second-instance", templateId);
        List<String> ordered = new ArrayList<>(List.of(CLUSTER_ID, second));
        ordered.sort(null);
        String accepted = ordered.get(0);
        String rejected = ordered.get(1);
        h.rejectWhen(jid -> !jid.equals(accepted));

        // When / Then: pushes run in cluster_id order; the first accepts, the second rejects
        assertThatThrownBy(() -> h.templates.update(templateId, patch(map("min_idle_pods", 7))))
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(exc -> {
                    String detail = exc.getMessage();
                    assertThat(detail).contains("pending reclaim");
                    assertThat(detail).contains("(" + accepted + ")");
                    assertThat(detail).doesNotContain(rejected);
                    assertThat(detail).contains("\u5df2\u5207\u6362\u5230\u65b0\u914d\u7f6e");
                });
        assertThat(((Number) h.storedTemplate(templateId).get("min_idle_pods")).intValue()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @SuppressWarnings("unchecked")
    void update_inlineNewContainerBoundInSameRequest_pushedAndStoredAfterAccept(boolean reject) {
        // Given: Python test_inline_new_container_bound_in_same_request
        String templateId = h.boundOnlineCluster();
        h.reject(reject);
        Map<String, Object> newSidecar = map("container_id", "c-side-new", "name", "box", "image", "example/box:1",
                "ports", List.of(map("containerPort", 8321)));
        Map<String, Object> body = map("sidecar_container_ids", List.of("c-side-new"),
                "data", map("config_sync", map("containers", List.of(newSidecar))));

        // When
        Runnable call = () -> h.templates.update(templateId, patch(body));
        if (reject) {
            assertThatThrownBy(call::run).isInstanceOf(IllegalArgumentException.class);
        } else {
            call.run();
        }

        // Then: the new container is in the payload, otherwise the full contract would drop the scope
        Map<String, Object> rawdata = h.rawdata();
        assertThat(RuntimeSyncHarness.byContainerId(rawdata).get("c-side-new").get("image")).isEqualTo("example/box:1");
        assertThat(firstTemplate(rawdata).get("sidecar_container_ids")).isEqualTo(List.of("c-side-new"));
        assertThat((List<Object>) rawdata.get("scopes")).hasSize(1);
        Map<String, Object> storedContainer = h.storedContainer("c-side-new");
        Map<String, Object> storedTemplate = h.storedTemplate(templateId);
        if (reject) {
            assertThat(storedContainer).isNull();
            assertThat(storedTemplate.get("sidecar_container_ids")).isEqualTo(List.of());
        } else {
            assertThat(storedContainer.get("image")).isEqualTo("example/box:1");
            assertThat(storedTemplate.get("sidecar_container_ids")).isEqualTo(List.of("c-side-new"));
        }
    }

    @Test
    void update_noOnlineReference_storesWithoutPush() {
        // Given: a template without any instance binding
        h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(RuntimeSyncHarness.containerC1()));
        Map<String, Object> body = new LinkedHashMap<>(RuntimeSyncHarness.serviceTemplateS1());
        body.put("data", null);
        String templateId = h.templates.create(ServiceConfigTemplateCreateBody.modelValidate(body)).templateId();
        h.reject(true);

        // When
        ServiceConfigTemplateOut out = h.templates.update(templateId, patch(map("pod_ttl", 900))).orElseThrow();

        // Then
        assertThat(out.podTtl()).isEqualTo(900);
        assertThat(h.calls).isEmpty();
    }

    @Test
    void update_emptyBody_returnsCurrentAndUnknownIdReturnsEmpty() {
        // Given
        String templateId = h.boundOnlineCluster();

        // When / Then
        assertThat(h.templates.update(templateId, Map.of())).isPresent();
        assertThat(h.templates.update("missing", Map.of("pod_ttl", 1))).isEmpty();
        assertThat(h.calls).isEmpty();
    }

    @Test
    void create_inlineLegacyContainers_extractedIntoCatalogAndStrippedFromData() {
        // Given: S1 still carries data.config_sync.containers (legacy import shape)
        ServiceConfigTemplateCreateBody body = ServiceConfigTemplateCreateBody.modelValidate(
                RuntimeSyncHarness.serviceTemplateS1());

        // When
        ServiceConfigTemplateOut out = h.templates.create(body);

        // Then
        assertThat(out.data()).isEqualTo(map("demo", "s1"));
        assertThat(out.mainImage()).isEqualTo(DEMO_AGENT_IMAGE);
        assertThat(out.boundContainers()).hasSize(1);
        assertThat(out.boundContainers().get(0).modelDump()).isEqualTo(map("container_id", DEMO_MAIN_CID,
                "template_id", DEMO_MAIN_CID, "template_name", "agent-server", "image", DEMO_AGENT_IMAGE));
        assertThat(h.storedContainer(DEMO_MAIN_CID)).isNotNull();
    }

    @Test
    void create_unknownBindings_rejectedWithPythonMessages() {
        // Given
        Map<String, Object> base = new LinkedHashMap<>(RuntimeSyncHarness.serviceTemplateS1());
        base.put("data", null);

        // When / Then: missing main container
        assertThatThrownBy(() -> h.templates.create(ServiceConfigTemplateCreateBody.modelValidate(base)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bound main container template not found: " + DEMO_MAIN_CID);

        h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(RuntimeSyncHarness.containerC1()));
        Map<String, Object> withSidecar = new LinkedHashMap<>(base);
        withSidecar.put("sidecar_container_ids", List.of("c-missing"));
        assertThatThrownBy(() -> h.templates.create(ServiceConfigTemplateCreateBody.modelValidate(withSidecar)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bound sidecar container template not found: c-missing");
    }

    @Test
    void assertBoundContainersExist_initMarkers_validatedAgainstSidecars() {
        // Given
        h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(RuntimeSyncHarness.containerC1()));
        Map<String, Object> side = new LinkedHashMap<>(RuntimeSyncHarness.containerC1());
        side.put("container_id", "c-side");
        h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(side));

        // When / Then
        assertThatThrownBy(() -> h.module.assertBoundContainersExist(h.handler, DEMO_MAIN_CID, List.of("c-side"),
                List.of(" "), null))
                .hasMessage("init_sidecar_container_ids entries must be non-empty strings");
        assertThatThrownBy(() -> h.module.assertBoundContainersExist(h.handler, DEMO_MAIN_CID, List.of("c-side"),
                List.of("c-side", "c-side"), null))
                .hasMessage("init_sidecar_container_ids has duplicates: ['c-side', 'c-side']");
        assertThatThrownBy(() -> h.module.assertBoundContainersExist(h.handler, DEMO_MAIN_CID, List.of(),
                List.of("c-side"), null))
                .hasMessage("init_sidecar_container_ids entry 'c-side' must also be listed in sidecar_container_ids");
        h.module.assertBoundContainersExist(h.handler, DEMO_MAIN_CID, List.of("c-side"), List.of("c-side"), null);
        assertThat(ServiceConfigTemplate.pyRepr(List.of("it's", "a\\b", "q\"'"))).isEqualTo(
                "[\"it's\", 'a\\\\b', 'q\"\\'']");
        // Pending inline ids count as existing.
        h.module.assertBoundContainersExist(h.handler, "c-pending", List.of(), null, java.util.Set.of("c-pending"));
    }

    @Test
    void listTemplates_searchMatchesMainImage() {
        // Given
        h.boundOnlineCluster();

        // When
        Map<String, Object> byImage = h.templates.listTemplates(
                ServiceConfigTemplateListQuery.modelValidate(map("search", "AGENT-SERVER:latest")));
        Map<String, Object> miss = h.templates.listTemplates(
                ServiceConfigTemplateListQuery.modelValidate(map("search", "nothing-matches")));

        // Then
        assertThat(((Number) byImage.get("total")).intValue()).isEqualTo(1);
        assertThat(TemplateTestSupport.templateIds(byImage.get("items"))).hasSize(1);
        assertThat(((Number) miss.get("total")).intValue()).isZero();
    }

    @Test
    void delete_referencedByServiceResource_raisesTemplateInUse() {
        // Given
        String templateId = h.boundOnlineCluster();

        // When / Then
        assertThatThrownBy(() -> h.templates.delete(templateId))
                .isInstanceOf(TemplateInUseError.class)
                .hasMessageContaining("cannot delete template: 1 instance service resource reference(s) exist, "
                        + "remove grants first");
        h.handler.delete("instance_service_resource", Map.of("cluster_id", CLUSTER_ID));
        assertThat(h.templates.delete(templateId)).isTrue();
        assertThat(h.templates.delete(templateId)).isFalse();
        // The container catalog is global: deleting the template does not cascade.
        assertThat(h.storedContainer(DEMO_MAIN_CID)).isNotNull();
    }

    @Test
    void stripWireContainersIfAny_legacyData_keepsOtherKeys() {
        // Given / When / Then
        assertThat(ServiceConfigTemplate.stripWireContainersIfAny(
                map("scopes", List.of(), "config_sync", map("containers", List.of(), "x", 1))))
                .contains(map("scopes", List.of(), "config_sync", map("x", 1)));
        assertThat(ServiceConfigTemplate.stripWireContainersIfAny(map("config_sync", map("containers", List.of()))))
                .isEmpty();
        assertThat(ServiceConfigTemplate.stripWireContainersIfAny(map())).contains(map());
        assertThat(ServiceConfigTemplate.stripWireContainersIfAny("not a dict")).isEmpty();
    }
}
