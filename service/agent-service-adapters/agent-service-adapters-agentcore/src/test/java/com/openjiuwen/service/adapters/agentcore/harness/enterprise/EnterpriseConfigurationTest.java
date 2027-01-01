/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.TemplateSlot;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayStore;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.credential.CredentialSceneType;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class EnterpriseConfigurationTest {

    @Test
    void enterpriseConfigurationDecryptsTaskMemoryApiKeyWithItsScene() {
        Map<String, Object> row = Map.of(
                "enabled", true,
                "llm_model", "llm",
                "embedding_model", "embed",
                "api_key", "ciphertext");
        AtomicInteger scene = new AtomicInteger(-1);
        CredentialDecryptor decryptor = new CredentialDecryptor() {
            @Override
            public String decrypt(String ciphertext) {
                return decrypt(ciphertext, -1);
            }

            @Override
            public String decrypt(String ciphertext, int sceneType) {
                scene.set(sceneType);
                return "plain-task-key";
            }
        };
        TestGatewayAccess access = new TestGatewayAccess(row);

        EnterpriseAgentOptions options = new EnterpriseConfiguration().enterpriseAgentOptions(
                EnterpriseEdition.resolve(EnterpriseEdition.EDITION_ENTERPRISE, key -> null),
                access, decryptor);

        assertThat(options.taskMemoryConfig()).isPresent()
                .get().extracting(config -> config.get("api_key"))
                .isEqualTo("plain-task-key");
        assertThat(scene.get()).isEqualTo(CredentialSceneType.TASK_MEMORY_API_KEY);
        assertThat(row).containsEntry("api_key", "ciphertext");
    }

    private static final class TestGatewayAccess implements GatewayStore, GatewayAccess {
        private final Map<String, Object> taskMemoryConfig;

        private TestGatewayAccess(Map<String, Object> taskMemoryConfig) {
            this.taskMemoryConfig = taskMemoryConfig;
        }

        @Override
        public Optional<Map<String, Object>> findInstanceAgentResource(String resourceId) {
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> findAgentTemplate(String templateId) {
            return Optional.empty();
        }

        @Override
        public List<Map<String, Object>> findEnabledTemplates(
                TemplateSlot slot, Collection<String> templateIds) {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> findTaskMemoryConfig() {
            return Optional.of(taskMemoryConfig);
        }

        @Override
        public List<Map<String, Object>> findWorkspaceQuotaPolicies() {
            return List.of();
        }

        @Override
        public List<Map<String, Object>> findLoggingConfigs() {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> findUserPreference(String userId) {
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> findWorkspaceQuotaUsage(
                String userId, String groupId, String botId) {
            return Optional.empty();
        }

        @Override
        public void insertWorkspaceQuotaUsage(
                String userId, String groupId, String botId, long usedBytes, LocalDateTime reportedAt) {
        }

        @Override
        public void updateWorkspaceQuotaUsage(
                String userId, String groupId, String botId, long usedBytes, LocalDateTime reportedAt) {
        }

        @Override
        public void close() {
        }
    }
}
