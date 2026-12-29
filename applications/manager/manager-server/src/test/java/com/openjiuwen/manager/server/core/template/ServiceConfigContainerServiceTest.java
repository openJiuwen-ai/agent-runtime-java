/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.BUSY;
import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.DEMO_AGENT_IMAGE;
import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.DEMO_MAIN_CID;
import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.schemas.ServiceConfigContainerCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerListQuery;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerOut;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerUpdateBody;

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
 * Port of the container template cases of tests/unit_tests/manager/test_template_save_after_runtime_accept.py
 * (issue #7170) against {@link ServiceConfigContainerService}, plus service-level checks of
 * service_config_container.py (wire/row conversion, metadata in {@code data._meta}, rename and delete guards,
 * in-memory list filtering and sorting).
 *
 * @since 2026-12-18
 */
class ServiceConfigContainerServiceTest {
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

    private static ServiceConfigContainerUpdateBody patch(Map<String, Object> body) {
        return ServiceConfigContainerUpdateBody.modelValidate(body);
    }

    private ServiceConfigContainerOut createContainer(String containerId, String templateName, boolean enabled) {
        Map<String, Object> body = new LinkedHashMap<>(RuntimeSyncHarness.containerC1());
        body.put("container_id", containerId);
        body.put("template_name", templateName);
        body.put("enabled", enabled);
        return h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(body));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void update_imageOfBoundContainer_storedOnlyAfterRuntimeAccepts(boolean reject) {
        // Given: Python test_container_image_saved_only_after_runtime_accepts
        h.boundOnlineCluster();
        h.reject(reject);

        // When
        Runnable call = () -> h.containerService.update(DEMO_MAIN_CID, patch(map("image", "example/agent:v2")));
        if (reject) {
            assertThatThrownBy(call::run).isInstanceOf(IllegalArgumentException.class).hasMessage(BUSY);
        } else {
            call.run();
        }

        // Then: the pushed state is the target (new image), not the stored value
        Map<String, Map<String, Object>> pushed = RuntimeSyncHarness.byContainerId(h.rawdata());
        assertThat(pushed.get(DEMO_MAIN_CID).get("image")).isEqualTo("example/agent:v2");
        assertThat(h.storedContainer(DEMO_MAIN_CID).get("image")).isEqualTo(reject ? DEMO_AGENT_IMAGE
                : "example/agent:v2");
    }

    @Test
    void update_containerNotBoundByOnlineInstance_skipsRuntime() {
        // Given: Python test_container_unbound_by_online_instance_skips_runtime
        h.reject(true);
        h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(RuntimeSyncHarness.containerC1()));

        // When
        ServiceConfigContainerOut patched = h.containerService.update(DEMO_MAIN_CID,
                patch(map("image", "example/agent:v2"))).orElseThrow();

        // Then
        assertThat(patched.image()).isEqualTo("example/agent:v2");
        assertThat(h.calls).isEmpty();
    }

    @Test
    void create_duplicateContainerId_rejected() {
        // Given
        createContainer("c-1", "One", true);

        // When / Then
        assertThatThrownBy(() -> createContainer(" c-1 ", "Again", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("container_id already exists: c-1");
    }

    @Test
    void create_metadataStoredInDataMeta_projectedToOut() {
        // Given / When
        ServiceConfigContainerOut out = createContainer("c-1", "One", false);

        // Then
        assertThat(out.templateId()).isEqualTo("c-1");
        assertThat(out.templateName()).isEqualTo("One");
        assertThat(out.enabled()).isFalse();
        assertThat(out.referenceCount()).isZero();
        assertThat(out.data()).isEqualTo(map("_meta", map("template_name", "One",
                "description", "main container template", "enabled", false)));
        assertThat(out.createdAt()).endsWith("Z");
    }

    @Test
    void update_renameWhileBound_rejected() {
        // Given
        h.boundOnlineCluster();

        // When / Then
        assertThatThrownBy(() -> h.containerService.update(DEMO_MAIN_CID, patch(map("container_id", "c-new"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cannot rename container_id: bound by 1 runtime template(s), unbind them first");
    }

    @Test
    void update_renameUnbound_renamesRowButReturnsEmptyLikePython() {
        // Given
        createContainer("c-old", "Old", true);
        createContainer("c-taken", "Taken", true);
        h.reject(true);

        // When / Then
        assertThatThrownBy(() -> h.containerService.update("c-old", patch(map("container_id", "c-taken"))))
                .hasMessage("container_id already exists: c-taken");
        // Python quirk kept for parity: handler.update re-reads by the old container_id (not the primary key) and
        // gets None, so update() returns None before its rename read-back branch, although the row was renamed.
        assertThat(h.containerService.update("c-old", patch(map("container_id", "c-new",
                "template_name", "Renamed")))).isEmpty();
        assertThat(h.storedContainer("c-old")).isNull();
        assertThat(h.containerService.get("c-new").orElseThrow().templateName()).isEqualTo("Renamed");
        assertThat(h.calls).isEmpty();
    }

    @Test
    void update_metadataOnly_mergesIntoMetaKeepingOtherDataKeys() {
        // Given
        Map<String, Object> body = new LinkedHashMap<>(RuntimeSyncHarness.containerC1());
        body.put("data", map("deployment_default", true));
        h.containerService.create(ServiceConfigContainerCreateBody.modelValidate(body));

        // When
        ServiceConfigContainerOut out = h.containerService.update(DEMO_MAIN_CID,
                patch(map("description", "changed"))).orElseThrow();

        // Then
        assertThat(out.description()).isEqualTo("changed");
        assertThat(out.data()).containsEntry("deployment_default", true);
        assertThat(out.templateName()).isEqualTo("Default AgentServer container");
    }

    @Test
    void delete_boundContainer_rejectedThenAllowedAfterUnbind() {
        // Given
        String templateId = h.boundOnlineCluster();

        // When / Then
        assertThatThrownBy(() -> h.containerService.delete(DEMO_MAIN_CID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cannot delete container template: bound by 1 runtime template(s), unbind them first");
        h.handler.delete("instance_service_resource", Map.of("cluster_id", RuntimeSyncHarness.CLUSTER_ID));
        assertThat(h.templates.delete(templateId)).isTrue();
        assertThat(h.containerService.delete(DEMO_MAIN_CID)).isTrue();
        assertThat(h.containerService.delete(DEMO_MAIN_CID)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void listContainers_enabledFilterAndTemplateNameSort_inMemory() {
        // Given
        createContainer("c-a", "Bravo", true);
        createContainer("c-b", "Alpha", false);
        createContainer("c-c", "Charlie", true);

        // When
        Map<String, Object> asc = h.containerService.listContainers(
                ServiceConfigContainerListQuery.modelValidate(map("sort_by", "template_name", "sort_order", "asc")));
        Map<String, Object> desc = h.containerService.listContainers(
                ServiceConfigContainerListQuery.modelValidate(map("sort_by", "template_name", "sort_order", "desc")));
        Map<String, Object> enabled = h.containerService.listContainers(
                ServiceConfigContainerListQuery.modelValidate(map("enabled", true, "search", "c-")));
        Map<String, Object> paged = h.containerService.listContainers(
                ServiceConfigContainerListQuery.modelValidate(map("page", 2, "page_size", 2,
                        "sort_by", "template_name")));

        // Then
        assertThat(TemplateTestSupport.templateIds(asc.get("items"))).containsExactly("c-b", "c-a", "c-c");
        assertThat(TemplateTestSupport.templateIds(desc.get("items"))).containsExactly("c-c", "c-a", "c-b");
        assertThat(TemplateTestSupport.templateIds(enabled.get("items"))).containsExactlyInAnyOrder("c-a", "c-c");
        assertThat(enabled.get("total")).isEqualTo(2);
        assertThat(paged.get("total")).isEqualTo(3);
        assertThat(TemplateTestSupport.templateIds(paged.get("items"))).containsExactly("c-c");
        assertThat(((List<Map<String, Object>>) asc.get("items")).get(0)).containsKey("reference_count");
    }

    @Test
    void wireToRow_and_rowToWire_matchPythonDefaultsAndKeys() {
        // Given
        Map<String, Object> wire = map("container_id", " c-1 ", "image", "img", "envFrom", List.of(),
                "volume_mounts", List.of(map("name", "v")), "data", "not-a-dict");

        // When
        Map<String, Object> row = ServiceConfigContainer.wireToRow(wire);
        Map<String, Object> back = ServiceConfigContainer.rowToWire(row);

        // Then
        assertThat(row).containsEntry("container_id", "c-1").containsEntry("name", "agent")
                .containsEntry("image_pull_policy", "IfNotPresent").containsEntry("env_from", List.of())
                .containsEntry("volume_mounts", List.of(map("name", "v"))).containsEntry("ports", null)
                .containsEntry("data", null);
        assertThat(back).isEqualTo(map("container_id", "c-1", "name", "agent", "image", "img",
                "imagePullPolicy", "IfNotPresent", "envFrom", List.of(), "volumeMounts", List.of(map("name", "v"))));
        assertThatThrownBy(() -> ServiceConfigContainer.wireToRow(map("container_id", " ")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("container_id is required");
    }

    @Test
    void extractAndStripContainers_keepOnlyWiresWithContainerId() {
        // Given
        Map<String, Object> data = map("scopes", List.of("s"), "config_sync",
                map("containers", List.of(map("container_id", "c-1"), map("container_id", ""), "x")));

        // When / Then
        assertThat(ServiceConfigContainer.extractWireContainers(data)).containsExactly(map("container_id", "c-1"));
        assertThat(ServiceConfigContainer.stripContainersFromData(data)).contains(map("scopes", List.of("s")));
        assertThat(ServiceConfigContainer.stripContainersFromData(map())).isEmpty();
        assertThat(ServiceConfigContainer.extractWireContainers(List.of())).isEmpty();
    }

    @Test
    void buildWireContainerRow_defaultTemplateName_fallsBackToWireNameThenContainerId() {
        // Given / When
        Map<String, Object> named = ServiceConfigContainer.buildWireContainerRow(map("container_id", "c-1",
                "name", "box", "enabled", false));
        Map<String, Object> bare = ServiceConfigContainer.buildWireContainerRow(map("container_id", "c-2"));

        // Then
        assertThat(named.get("data")).isEqualTo(map("_meta", map("template_name", "box", "description", null,
                "enabled", false)));
        // The wire has no name: the row default "agent" wins over the container id (Python order).
        assertThat(bare.get("data")).isEqualTo(map("_meta", map("template_name", "agent", "description", null,
                "enabled", true)));
    }

    @Test
    void upsertWireContainers_existingRow_keepsCatalogMetadata() {
        // Given
        createContainer(DEMO_MAIN_CID, "Catalog name", false);
        List<Map<String, Object>> wires = new ArrayList<>();
        wires.add(map("container_id", DEMO_MAIN_CID, "name", "agent-server", "image", "new:1",
                "template_name", "Wire name"));

        // When
        h.containers.upsertWireContainers(h.handler, wires);

        // Then
        Map<String, Object> stored = h.storedContainer(DEMO_MAIN_CID);
        assertThat(stored.get("image")).isEqualTo("new:1");
        assertThat(ServiceConfigContainer.metaOf(stored)).containsEntry("template_name", "Catalog name")
                .containsEntry("enabled", false);
    }

    @Test
    void loadWiresForTemplate_overridesReplaceAndAddInReferenceOrder() {
        // Given
        createContainer(DEMO_MAIN_CID, "Main", true);
        Map<String, Object> templateRow = map("main_container_id", DEMO_MAIN_CID,
                "sidecar_container_ids", List.of("c-new", DEMO_MAIN_CID));
        Map<String, Map<String, Object>> overrides = new LinkedHashMap<>();
        overrides.put("c-new", map("container_id", "c-new", "image", "n"));

        // When
        List<Map<String, Object>> wires = h.containers.loadWiresForTemplate(h.handler, templateRow, overrides);

        // Then
        assertThat(wires).extracting(w -> w.get("container_id")).containsExactly(DEMO_MAIN_CID, "c-new");
        assertThat(ServiceConfigContainer.referencedContainerIds(templateRow)).containsExactly(DEMO_MAIN_CID,
                "c-new");
    }

    @Test
    void loadWiresForTemplate_emptyCatalog_fallsBackToLegacyData() {
        // Given
        Map<String, Object> templateRow = map("main_container_id", DEMO_MAIN_CID, "data",
                map("config_sync", map("containers", List.of(RuntimeSyncHarness.demoMainContainer()))));

        // When / Then
        assertThat(h.containers.loadWiresForTemplate(h.handler, templateRow)).hasSize(1);
        assertThat(h.containers.mainImageFromTable(h.handler, templateRow)).contains(DEMO_AGENT_IMAGE);
    }
}
