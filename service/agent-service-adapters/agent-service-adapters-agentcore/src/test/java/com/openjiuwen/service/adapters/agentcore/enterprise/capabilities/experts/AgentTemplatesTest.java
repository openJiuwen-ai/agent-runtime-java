/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubInstallState;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubInstallState.Record;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Verifies the enterprise visibility of agent templates: a user's own and a built-in package are always
 * visible, a Hub-installed package needs the request grant, and a Hub asset id resolves to its runtime
 * package id.
 */
class AgentTemplatesTest {

    @TempDir
    Path root;

    @Test
    void aUserOwnedPackageIsVisibleWithoutAGrant() throws IOException {
        packageOf("local", "pkg-own");
        AgentTemplates templates = new AgentTemplates(agentWorkspace(), List.of());

        assertThat(templates.list()).extracting(card -> card.get("id")).contains("pkg-own");
    }

    @Test
    void aBuiltInPackageIsVisibleWithoutAGrant() throws IOException {
        packageOf("built_in", "pkg-builtin");
        AgentTemplates templates = new AgentTemplates(agentWorkspace(), List.of());

        assertThat(templates.list()).extracting(card -> card.get("id")).contains("pkg-builtin");
    }

    @Test
    void aHubInstalledPackageNeedsTheGrantAndItsAssetIdResolves() throws IOException {
        packageOf("local", "pkg-hub");
        HubInstallState state = new HubInstallState(kindRoot());
        state.put(new Record("asset-1", "agent_template", "1.0.0", "checksum", "2026-12-25T00:00:00Z",
                "pkg-hub", "openjiuwen-hub", 0));

        assertThat(new AgentTemplates(agentWorkspace(), List.of()).list())
                .extracting(card -> card.get("id")).doesNotContain("pkg-hub");
        assertThat(new AgentTemplates(agentWorkspace(),
                List.of(new ExpertPackages.Package(ExpertPackages.Kind.AGENT_TEMPLATE, "asset-1"))).list())
                .extracting(card -> card.get("id")).contains("pkg-hub");
    }

    @Test
    void aMarketplaceHubSourceNeedsTheGrantEvenWithoutAHubLedgerRecord() throws IOException {
        packageOf("local", "pkg-market");
        Files.writeString(kindRoot().resolve("marketplace.json"),
                "{\"plugins\":[{\"id\":\"pkg-market\",\"source\":\"hub\",\"installed\":true}]}");

        assertThat(new AgentTemplates(agentWorkspace(), List.of()).list())
                .extracting(card -> card.get("id")).doesNotContain("pkg-market");
        assertThat(new AgentTemplates(agentWorkspace(),
                List.of(new ExpertPackages.Package(ExpertPackages.Kind.AGENT_TEMPLATE, "pkg-market"))).list())
                .extracting(card -> card.get("id")).contains("pkg-market");
    }

    private Path agentWorkspace() {
        return root.resolve("agent/workspace");
    }

    private Path kindRoot() {
        return agentWorkspace().resolve("plugins/agent_templates");
    }

    private void packageOf(String source, String name) throws IOException {
        Path directory = kindRoot().resolve(source).resolve(name);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("manifest.json"),
                "{\"package_type\":\"agent_template\",\"name\":\"" + name + "\",\"display_name\":\""
                        + name + "\"}");
    }

    @Test
    void aShowCardCarriesTheMarketplaceRuntimeQuickInputsAndPersona() throws IOException {
        Path directory = kindRoot().resolve("local/pkg-card");
        Files.createDirectories(directory.resolve("persona/zh"));
        Files.writeString(directory.resolve("manifest.json"),
                "{\"package_type\":\"agent_template\",\"name\":\"pkg-card\","
                        + "\"display_name\":\"Card\",\"quick_inputs\":[\"hello\"],"
                        + "\"runtime\":{\"provider_name\":\"local\"}}");
        Files.writeString(directory.resolve("persona/zh/persona.md"), "persona text");
        Files.writeString(kindRoot().resolve("marketplace.json"),
                "{\"plugins\":[{\"id\":\"pkg-card\",\"installed\":true}]}");

        java.util.Map<String, Object> card = new AgentTemplates(agentWorkspace(), List.of()).show("pkg-card");

        assertThat(card).containsEntry("installed", true)
                .containsEntry("quickInputs", List.of("hello"))
                .containsEntry("persona", "persona text");
        assertThat(((java.util.Map<?, ?>) card.get("runtime")).get("provider_name")).isEqualTo("local");
    }
}
