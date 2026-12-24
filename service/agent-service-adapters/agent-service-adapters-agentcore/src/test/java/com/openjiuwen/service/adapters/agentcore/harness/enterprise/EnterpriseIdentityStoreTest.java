/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Verifies the port of the Python {@code agent_identity_store}: the record of a tenant workspace, the upsert
 * by agent id and the rule that a failure never reaches the request.
 */
class EnterpriseIdentityStoreTest {

    @TempDir
    Path agentRoot;

    @Test
    void theFirstIdentityCreatesTheRecord() throws IOException {
        EnterpriseIdentityStore.persist(agentRoot, identity("agent-1", "runtime-1", "template-1"));

        EnterpriseIdentityStore.Record record = EnterpriseIdentityStore.read(agentRoot);
        assertThat(record.currentAgentId()).isEqualTo("agent-1");
        assertThat(record.agents()).hasSize(1);
        assertThat(record.agents().get(0)).containsEntry("agent_id", "agent-1")
                .containsEntry("runtime_template_id", "runtime-1")
                .containsEntry("agent_template_id", "template-1")
                .containsKey("updated_at");
        Path file = EnterpriseIdentityStore.identityFile(agentRoot);
        assertThat(file).isEqualTo(agentRoot.resolve("workspace").resolve(".agent_identity.json"));
        assertThat(Files.readString(file, StandardCharsets.UTF_8))
                .contains("\"schema_version\" : 1")
                .contains("\"current_agent_id\" : \"agent-1\"");
    }

    @Test
    void anUnchangedIdentityLeavesTheRecordAsItIs() throws IOException {
        EnterpriseIdentityStore.persist(agentRoot, identity("agent-1", "runtime-1", "template-1"));
        Path file = EnterpriseIdentityStore.identityFile(agentRoot);
        FileTime written = Files.getLastModifiedTime(file);
        String content = Files.readString(file, StandardCharsets.UTF_8);

        EnterpriseIdentityStore.persist(agentRoot, identity("agent-1", "runtime-1", "template-1"));

        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(content);
        assertThat(Files.getLastModifiedTime(file)).isEqualTo(written);
    }

    @Test
    void aChangedIdentityReplacesTheEntryAndAnotherAgentIsAdded() {
        EnterpriseIdentityStore.persist(agentRoot, identity("agent-1", "runtime-1", "template-1"));
        EnterpriseIdentityStore.persist(agentRoot, identity("agent-1", "runtime-1", "template-2"));
        EnterpriseIdentityStore.persist(agentRoot, identity("agent-2", "runtime-2", "template-2"));

        EnterpriseIdentityStore.Record record = EnterpriseIdentityStore.read(agentRoot);
        assertThat(record.currentAgentId()).isEqualTo("agent-2");
        assertThat(record.agents()).hasSize(2);
        assertThat(record.agents().get(0)).containsEntry("agent_id", "agent-1")
                .containsEntry("agent_template_id", "template-2");
        assertThat(record.agents().get(1)).containsEntry("agent_id", "agent-2");
    }

    @Test
    void anIdentityWithoutAnAgentIdWritesNothing() {
        EnterpriseIdentityStore.persist(agentRoot, identity("  ", "runtime-1", "template-1"));
        EnterpriseIdentityStore.persist(agentRoot, Map.of("agent_name", "Assistant"));
        EnterpriseIdentityStore.persist(agentRoot, "not an object");
        EnterpriseIdentityStore.persist(agentRoot, null);

        assertThat(Files.exists(EnterpriseIdentityStore.identityFile(agentRoot))).isFalse();
    }

    @Test
    void aRecordThatCannotBeReadIsTreatedAsAbsentAndReplaced() throws IOException {
        Path file = EnterpriseIdentityStore.identityFile(agentRoot);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{not json", StandardCharsets.UTF_8);

        assertThat(EnterpriseIdentityStore.read(agentRoot).agents()).isEmpty();
        EnterpriseIdentityStore.persist(agentRoot, identity("agent-1", "runtime-1", "template-1"));
        assertThat(EnterpriseIdentityStore.read(agentRoot).agents()).hasSize(1);
    }

    @Test
    void anUnwritableWorkspaceOnlyLogs() throws IOException {
        // A file where the workspace directory belongs makes every write fail.
        Path blocked = Files.createFile(agentRoot.resolve("blocked"));

        EnterpriseIdentityStore.persist(blocked, identity("agent-1", "runtime-1", "template-1"));

        assertThat(EnterpriseIdentityStore.read(blocked).agents()).isEmpty();
    }

    @Test
    void aRequestNamesAnAgentWhenItsIdentityCarriesAnAgentId() {
        Map<String, Object> named = new LinkedHashMap<>();
        named.put("agent_identity", Map.of("agent_id", "agent-1"));
        Map<String, Object> unnamed = new LinkedHashMap<>();
        unnamed.put("agent_identity", Map.of("agent_id", " "));
        Map<String, Object> none = new LinkedHashMap<>();

        assertThat(EnterpriseIdentityStore.namesAnAgent(named)).isTrue();
        assertThat(EnterpriseIdentityStore.namesAnAgent(unnamed)).isFalse();
        assertThat(EnterpriseIdentityStore.namesAnAgent(none)).isFalse();
        assertThat(EnterpriseIdentityStore.namesAnAgent(null)).isFalse();
    }

    private static Map<String, Object> identity(String agentId, String runtimeTemplateId,
            String agentTemplateId) {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("agent_id", agentId);
        identity.put("runtime_template_id", runtimeTemplateId);
        identity.put("agent_template_id", agentTemplateId);
        identity.put("agent_name", "Assistant");
        return identity;
    }
}
