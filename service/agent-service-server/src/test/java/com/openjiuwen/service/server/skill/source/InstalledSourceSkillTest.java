/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.skill.SkillStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Verifies how the skills page shows skills of a source, installed by the user or the administrator.
 *
 * @since 2026-12-28
 */
class InstalledSourceSkillTest {

    @TempDir
    Path home;

    @Test
    void list_skillsOfASource_showOriginVersionAndState() throws IOException {
        try (FakeSkillHub hub = new FakeSkillHub()) {
            List<Map<String, Object>> rows = List.of(Map.of("kind", "skill", "source_entry", Map.of("source_id",
                    "hub-a", "provider_type", "swarmskillhub", "endpoint_ref", hub.address(), "allow_insecure_http",
                    true, "download_policy", Map.of("allowed_hosts", List.of("127.0.0.1")))));
            EnterpriseEdition edition = EnterpriseEdition.resolve("enterprise", name -> null);
            SourceSkillMethods methods = new SourceSkillMethods(request -> rows, new ArtifactDownloads(), name -> null,
                    edition);
            GatewayAccess gateway = (GatewayAccess) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {GatewayAccess.class}, (proxy, method, arguments) -> null);
            try (EnterpriseWorkspace workspace = new EnterpriseWorkspace(home, edition, gateway, name -> null)) {
                SkillStore store = new SkillStore(workspace.profileRoot("t1").resolve("agent/workspace/skills"),
                        home.resolve("builtin"), null);
                Map<String, Object> row = Map.of("skill_id", FakeSkillHub.SKILL, "source_id", "hub-a", "version_id",
                        "v1");
                workspace.syncPrebuiltSkills("t1", List.of(row), methods.prebuiltDownload(rows));
                assertThat(store.list()).singleElement().satisfies(skill -> assertThat(skill)
                        .containsEntry("source_type", "prebuilt").containsEntry("removable", false)
                        .containsEntry("sync_status", "synced").containsEntry("consistency", "ok")
                        .containsEntry("version_id", "v1").containsEntry("version", "v1")
                        .containsKey("installation_id"));

                workspace.syncPrebuiltSkills("t1", List.of(), methods.prebuiltDownload(rows));
                assertThat(store.list()).isEmpty();

                methods.answer(new E2ARequestContext("skills.source.install", Map.of("source_id", "hub-a", "skill_id",
                        FakeSkillHub.SKILL, "version_id", "v1", "version", "1.5", "author", "Ann", "display_name",
                        "Title"), "s1", "r1", "user", "web", false, null), store);
                assertThat(store.list()).singleElement().satisfies(skill -> assertThat(skill)
                        .containsEntry("source_type", "user").containsEntry("removable", true)
                        .containsEntry("version", "1.5").containsEntry("author", "Ann")
                        .containsEntry("market_display_name", "Title").containsEntry("display_name", "Title")
                        .containsEntry("consistency", "ok").doesNotContainKey("sync_status"));
            }
        }
    }
}
