/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.BUSY;
import static com.openjiuwen.manager.server.core.template.RuntimeSyncHarness.CLUSTER_ID;
import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests of {@link PushTemplateToRuntime} (manager_server/core/template/push_template_to_runtime.py): reference
 * collection through {@code jid_template_ref} with the grant-table fallback, ref_count bookkeeping, online-only
 * full sync and the partial-apply error. The end-to-end save ordering is covered by
 * {@link ServiceConfigTemplateServiceTest} (port of test_template_save_after_runtime_accept.py).
 *
 * @since 2026-12-18
 */
class PushTemplateToRuntimeTest {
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

    @Test
    void serviceConfigSlotPair_stripsTemplateId() {
        // Given / When / Then
        assertThat(PushTemplateToRuntime.serviceConfigSlotPair(" tpl-1 "))
                .isEqualTo(Map.entry("service_config", "tpl-1"));
        assertThat(PushTemplateToRuntime.SERVICE_CONFIG_TEMPLATES_KIND).isEqualTo("service_config_templates");
    }

    @Test
    void collectClusterIdsForServiceTemplate_noIndex_scansGrantTable() {
        // Given
        ServiceTemplateFixture.bindServiceTemplate(h.handler, "c-b", "tpl-1");
        ServiceTemplateFixture.bindServiceTemplate(h.handler, "c-a", "tpl-1");

        // When / Then
        assertThat(h.pushTemplateToRuntime.collectClusterIdsForServiceTemplate(h.handler, "tpl-1"))
                .containsExactlyInAnyOrder("c-a", "c-b");
        assertThat(h.pushTemplateToRuntime.collectClusterIdsForServiceTemplate(h.handler, "  ")).isEmpty();
    }

    private void insertIndexRow(String clusterId, String templateId, int refCount) {
        OffsetDateTime now = OffsetDateTime.now(GatewayPushFixture.CLOCK);
        h.handler.create("jid_template_ref", map("cluster_id", clusterId, "slot",
                TemplateSlotSchemas.SERVICE_CONFIG_SLOT, "template_id", templateId, "ref_count", refCount,
                "created_at", now, "updated_at", now));
    }

    @Test
    void collectClusterIdsForServiceTemplate_indexed_usesActiveIndexRowsOnly() {
        // Given: index rows exist (c-a active, c-z drained), the grant table also lists c-b
        insertIndexRow("c-a", "tpl-1", 1);
        insertIndexRow("c-z", "tpl-1", 0);
        ServiceTemplateFixture.bindServiceTemplate(h.handler, "c-b", "tpl-1");

        // When / Then: once indexed, the grant table is not scanned
        assertThat(h.pushTemplateToRuntime.collectClusterIdsForServiceTemplate(h.handler, "tpl-1"))
                .containsExactly("c-a");
    }

    @Test
    void recordAndUnrecord_serviceConfigSlotNotIndexed_noIndexRowAndNoGatewayPush() {
        // Given: like Python, _apply_slot_pair_delta keeps only the slots of ordinary gateway template kinds, and
        // service_config is not one of them, so record/unrecord leave jid_template_ref untouched.
        h.pushTemplateToRuntime.recordServiceTemplateRefOnRuntime(h.handler, "c-a", "tpl-1");
        h.pushTemplateToRuntime.recordServiceTemplateRefOnRuntime(h.handler, " ", "tpl-1");

        // When
        h.pushTemplateToRuntime.unrecordServiceTemplateRefOnRuntime(h.handler, "c-a", "tpl-1");

        // Then
        assertThat(h.handler.countRecords("jid_template_ref", Map.of())).isZero();
        ServiceTemplateFixture.bindServiceTemplate(h.handler, "c-a", "tpl-1");
        assertThat(h.pushTemplateToRuntime.collectClusterIdsForServiceTemplate(h.handler, "tpl-1"))
                .containsExactly("c-a");
        assertThat(h.calls).isEmpty();
    }

    @Test
    void updateServiceTemplateOnReferencingRuntimes_unknownOrBlankTemplate_noPush() {
        // Given
        h.boundOnlineCluster();

        // When
        h.pushTemplateToRuntime.updateServiceTemplateOnReferencingRuntimes(h.handler, "missing", map(), null);
        h.pushTemplateToRuntime.updateServiceTemplateOnReferencingRuntimes(h.handler, " ", map(), null);

        // Then
        assertThat(h.calls).isEmpty();
    }

    @Test
    void updateServiceTemplateOnReferencingJids_skipsOfflineAndBlankIds() {
        // Given: one online instance and one offline instance
        h.boundOnlineCluster();
        ServiceTemplateFixture.createInstance(h.handler, "cluster-off", "off", "offline", "offline");
        h.reject(false);

        // When
        h.pushTemplateToRuntime.updateServiceTemplateOnReferencingJids(h.handler,
                new ArrayList<>(List.of(" ", "cluster-off", CLUSTER_ID)), null);

        // Then
        assertThat(h.calls).extracting(Map.Entry::getKey).containsExactly(CLUSTER_ID);
    }

    @Test
    void updateServiceTemplateOnReferencingJids_onlyBlankIds_noLookups() {
        // Given / When
        h.pushTemplateToRuntime.updateServiceTemplateOnReferencingJids(h.handler, Set.of("", " "), null);

        // Then
        assertThat(h.calls).isEmpty();
    }

    @Test
    void updateServiceTemplateOnReferencingJids_firstRejects_rethrowsOriginalError() {
        // Given: nothing has switched yet when the first instance rejects
        h.boundOnlineCluster();
        h.reject(true);

        // When / Then
        assertThatThrownBy(() -> h.pushTemplateToRuntime.updateServiceTemplateOnReferencingJids(h.handler,
                List.of(CLUSTER_ID), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(BUSY);
    }

    @Test
    void instanceLabels_nameAndIdOrIdOnly() {
        // Given
        List<Map<String, Object>> rows = List.of(map("cluster_id", "c-1", "cluster_name", "Sales"),
                map("cluster_id", "c-2", "cluster_name", "c-2"), map("cluster_id", "c-3", "cluster_name", null),
                map("cluster_id", " ", "cluster_name", "x"));

        // When / Then
        assertThat(PushTemplateToRuntime.instanceLabels(rows))
                .isEqualTo(map("c-1", "Sales(c-1)", "c-2", "c-2", "c-3", "c-3"));
    }

    @Test
    void partialApplyError_keepsCauseAndNamesSwitchedInstances() {
        // Given
        IllegalArgumentException cause = new IllegalArgumentException(BUSY);

        // When
        IllegalArgumentException error = PushTemplateToRuntime.partialApplyError(cause, List.of("A(a)", "B(b)"));

        // Then: the verbatim Python wire text "{exc} (N instances already switched: a, b; Manager not written)"
        assertThat(error.getMessage()).isEqualTo(BUSY + "\uff08\u53e6\u6709 2 \u4e2a\u5b9e\u4f8b\u5df2\u5207\u6362"
                + "\u5230\u65b0\u914d\u7f6e\uff1aA(a)\u3001B(b)\uff1b\u672c\u6b21\u672a\u5199\u5165 Manager\uff0c"
                + "\u91cd\u8bd5\u6210\u529f\u540e\u91cd\u65b0\u5bf9\u9f50\uff09");
        assertThat(error.getCause()).isSameAs(cause);
    }
}
