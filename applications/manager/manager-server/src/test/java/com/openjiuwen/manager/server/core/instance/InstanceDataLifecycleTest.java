/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.provider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.applicationconfig.AuditLogConfig;
import com.openjiuwen.manager.server.core.applicationconfig.ContentMaskingConfig;
import com.openjiuwen.manager.server.core.applicationconfig.CronPolicy;
import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.applicationconfig.LoggingConfig;
import com.openjiuwen.manager.server.core.applicationconfig.MemoryConfig;
import com.openjiuwen.manager.server.core.applicationconfig.ModelResponseLanguageDefault;
import com.openjiuwen.manager.server.core.applicationconfig.TaskMemoryConfig;
import com.openjiuwen.manager.server.core.applicationconfig.UserPreferenceDefault;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.core.quota.ClusterSync;
import com.openjiuwen.manager.server.core.template.PushAgentTemplateToGateway;
import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Tests of {@link InstanceDataLifecycle}. Ports tests/unit_tests/manager/test_instance_data_lifecycle_purge.py and
 * the {@code sync_data_to_gateway_on_register} cases of test_sync_data_to_gateway_app_configs.py.
 *
 * @since 2026-12-18
 */
class InstanceDataLifecycleTest {
    private static final String AGENT = InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName();
    private static final String SERVICE = InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName();
    private static final String GRANT = InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF.tableName();
    private static final Map<String, Object> ACK = Map.of("success_flag", true, "result", Map.of("synced", true),
            "transport", "http");

    /** All collaborators as mocks. */
    private static final class Mocks {
        final InstanceServiceModule module = mock(InstanceServiceModule.class);
        final RuntimeConfigSync runtimeSync = mock(RuntimeConfigSync.class);
        final Client client = mock(Client.class);
        final ClusterIdentity identity = mock(ClusterIdentity.class);
        final PushTemplateToGateway templates = mock(PushTemplateToGateway.class);
        final PushAgentTemplateToGateway agentTemplates = mock(PushAgentTemplateToGateway.class);
        final ClusterSync quota = mock(ClusterSync.class);
        final LoggingConfig logging = mock(LoggingConfig.class);
        final TaskMemoryConfig taskMemory = mock(TaskMemoryConfig.class);
        final MemoryConfig memory = mock(MemoryConfig.class);
        final AuditLogConfig audit = mock(AuditLogConfig.class);
        final CronPolicy cron = mock(CronPolicy.class);
        final UserPreferenceDefault pref = mock(UserPreferenceDefault.class);
        final ModelResponseLanguageDefault modelLang = mock(ModelResponseLanguageDefault.class);
        final LogMaskingRule logMasking = mock(LogMaskingRule.class);
        final ContentMaskingConfig contentMasking = mock(ContentMaskingConfig.class);

        InstanceDataLifecycle lifecycle() {
            return new InstanceDataLifecycle(new InstanceDataLifecycle.Collaborators(provider(module),
                    provider(runtimeSync), client, identity, templates, agentTemplates, quota,
                    new InstanceDataLifecycle.AppConfigModules(logging, taskMemory, memory, audit, cron, pref,
                            modelLang, logMasking, contentMasking)));
        }

        void ackAllPushes() {
            when(templates.syncReferencedTemplatesToGateway(any(), anyString())).thenReturn(Map.of("model", ACK));
            when(agentTemplates.pushAgentResourcesSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(logging.pushLoggingConfigSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(taskMemory.pushTaskMemoryConfigSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(memory.pushMemoryConfigSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(audit.pushAuditLogConfigSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(cron.pushCronPolicySyncToGateway(any(), anyString())).thenReturn(ACK);
            when(pref.pushUserPreferenceDefaultSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(modelLang.pushModelResponseLanguageDefaultSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(logMasking.pushLogMaskingRulesSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(contentMasking.pushContentMaskingConfigSyncToGateway(any(), anyString())).thenReturn(ACK);
            when(module.isLogMaskingSeeded(any(), anyString())).thenReturn(true);
        }
    }

    @Test
    void purgeManagerInstanceData_resourcesAndGrants_deleted() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenAnswer(inv -> {
            String table = inv.getArgument(0);
            if (SERVICE.equals(table)) {
                return List.of(Map.of("id", 11));
            }
            if (AGENT.equals(table)) {
                return List.of(Map.of("id", 21));
            }
            if (GRANT.equals(table)) {
                return List.of(Map.of("id", 31));
            }
            return List.of();
        });
        when(handler.delete(anyString(), anyMap())).thenReturn(true);

        // When
        Map<String, Integer> counts = new Mocks().lifecycle().purgeManagerInstanceData(handler, "jid-1");

        // Then
        assertThat(counts).containsEntry(SERVICE, 1).containsEntry(AGENT, 1).containsEntry(GRANT, 1);
        verify(handler).delete(SERVICE, Map.of("id", 11));
        verify(handler).delete(AGENT, Map.of("id", 21));
        verify(handler).delete(GRANT, Map.of("id", 31));
        ArgumentCaptor<String> listed = ArgumentCaptor.forClass(String.class);
        verify(handler, org.mockito.Mockito.atLeastOnce()).listRecords(listed.capture(),
                eq(Map.of("cluster_id", "jid-1")), eq(10_000), eq(0));
        Set<String> tables = new HashSet<>(listed.getAllValues());
        assertThat(tables).doesNotContain("package_allowlist").contains("jid_template_ref");
    }

    @Test
    void purgeRuntimeInstanceData_endpointPresent_pushesEmptyProjection() {
        // Given
        Mocks mocks = new Mocks();
        DbHandler handler = mock(DbHandler.class);
        when(mocks.runtimeSync.syncRuntimeConfig(any(), anyString(), any(), any(), any()))
                .thenReturn(Map.of("ok", true));

        // When
        Map<String, Object> result = mocks.lifecycle().purgeRuntimeInstanceData(handler, "jid-1");

        // Then
        assertThat(result).isEqualTo(Map.of("purged", true));
        verify(mocks.runtimeSync, times(1)).syncRuntimeConfig(handler, "jid-1", List.of(), null, null);
    }

    @Test
    void purgeRuntimeInstanceData_endpointMissing_skipped() {
        // Given
        Mocks mocks = new Mocks();
        DbHandler handler = mock(DbHandler.class);
        when(mocks.runtimeSync.syncRuntimeConfig(any(), anyString(), any(), any(), any()))
                .thenReturn(Map.of("skipped", true));

        // When
        Map<String, Object> result = mocks.lifecycle().purgeRuntimeInstanceData(handler, "jid-1");

        // Then
        assertThat(result).containsEntry("skipped", true).containsEntry("purged", false);
        verify(mocks.runtimeSync, times(1)).syncRuntimeConfig(handler, "jid-1", List.of(), null, null);
    }

    @Test
    void purgeInstanceAllData_order_runtimeThenGatewayThenManager() {
        // Given
        InstanceDataLifecycle lifecycle = spy(new Mocks().lifecycle());
        DbHandler handler = mock(DbHandler.class);
        List<String> order = new ArrayList<>();
        doAnswer(inv -> {
            order.add("runtime");
            return Map.of("purged", true);
        }).when(lifecycle).purgeRuntimeInstanceData(any(), anyString());
        doAnswer(inv -> {
            order.add("gateway");
            return Map.of("purged", true);
        }).when(lifecycle).purgeGatewayInstanceData(anyString());
        doAnswer(inv -> {
            order.add("manager");
            return Map.of("instance_service_resource", 1);
        }).when(lifecycle).purgeManagerInstanceData(any(), anyString());

        // When
        Map<String, Object> result = lifecycle.purgeInstanceAllData(handler, "jid-1");

        // Then
        assertThat(order).containsExactly("runtime", "gateway", "manager");
        assertThat(result.get("runtime")).isEqualTo(Map.of("purged", true));
        assertThat(result.get("gateway")).isEqualTo(Map.of("purged", true));
        assertThat(result.get("manager")).isEqualTo(Map.of("instance_service_resource", 1));
    }

    @Test
    void purgeGatewayInstanceData_pushRejected_notPurged() {
        // Given
        Mocks mocks = new Mocks();
        when(mocks.client.gatewayRequest(anyString(), anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalArgumentException("gateway endpoint is required"));

        // When
        Map<String, Object> result = mocks.lifecycle().purgeGatewayInstanceData("jid-1");

        // Then
        assertThat(result).isEqualTo(Map.of("purged", false));
        verify(mocks.client).gatewayRequest("jid-1", "POST", "/api/v1/instance-data-lifecycle",
                Map.of("op", "purge"));
    }

    @Test
    void syncDataToGatewayOnRegister_allSections_pushesApplicationConfigs() {
        // Given
        Mocks mocks = new Mocks();
        mocks.ackAllPushes();
        when(mocks.identity.pushClusterIdentityToGateway(any(), anyString())).thenReturn(ACK);
        DbHandler handler = mock(DbHandler.class);

        // When
        Map<String, Object> results = mocks.lifecycle().syncDataToGatewayOnRegister(handler, "jid-app");

        // Then
        verify(mocks.logging).pushLoggingConfigSyncToGateway(handler, "jid-app");
        verify(mocks.taskMemory).pushTaskMemoryConfigSyncToGateway(handler, "jid-app");
        verify(mocks.memory).pushMemoryConfigSyncToGateway(handler, "jid-app");
        verify(mocks.audit).pushAuditLogConfigSyncToGateway(handler, "jid-app");
        verify(mocks.cron).pushCronPolicySyncToGateway(handler, "jid-app");
        verify(mocks.pref).pushUserPreferenceDefaultSyncToGateway(handler, "jid-app");
        verify(mocks.modelLang).pushModelResponseLanguageDefaultSyncToGateway(handler, "jid-app");
        verify(mocks.contentMasking).pushContentMaskingConfigSyncToGateway(handler, "jid-app");
        assertThat(results).containsKeys("logging", "task_memory", "memory", "audit_log", "cron_policy",
                "user_preference_default", "model_response_language_default").doesNotContainKey("permissions");
        assertThat(results.get("content_masking")).isEqualTo(ACK);
        assertThat(results.keySet()).containsExactly("templates", "agent_resources", "logging", "task_memory",
                "memory", "audit_log", "cron_policy", "user_preference_default", "model_response_language_default",
                "log_masking_rule", "content_masking", "quota_policies", "cluster_identity",
                "jid_template_ref_rebuilt");
    }

    @Test
    void syncDataToGatewayOnRegister_clusterIdentityFails_laterSyncContinues() {
        // Given
        Mocks mocks = new Mocks();
        mocks.ackAllPushes();
        when(mocks.identity.pushClusterIdentityToGateway(any(), anyString()))
                .thenThrow(new IllegalStateException("404"));
        DbHandler handler = mock(DbHandler.class);

        // When
        Map<String, Object> results = mocks.lifecycle().syncDataToGatewayOnRegister(handler, "jid-app");

        // Then
        verify(mocks.logging, times(1)).pushLoggingConfigSyncToGateway(handler, "jid-app");
        verify(mocks.templates, times(1)).rebuildJidTemplateRefForGateway(handler, "jid-app");
        assertThat(results.get("logging")).isEqualTo(ACK);
        assertThat(results.get("cluster_identity")).isEqualTo(Map.of("synced", false));
    }
}
