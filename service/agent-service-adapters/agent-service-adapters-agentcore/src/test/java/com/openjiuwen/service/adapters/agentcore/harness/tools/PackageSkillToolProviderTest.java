/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Tests for the {@code package_skill} tool.
 */
class PackageSkillToolProviderTest {
    private static final String SKILL = "---\nname: demo\ndescription: >-\n  A\n  demo.\n---\nBody\n";

    @TempDir
    Path temporary;

    private Path workspace;
    private Path outside;

    @BeforeEach
    void createDraft() throws IOException {
        CwdContext.reset();
        // The delivery tool refuses links on the way, and the temporary directory of macOS is one.
        Path real = temporary.toRealPath();
        workspace = Files.createDirectory(real.resolve("workspace"));
        outside = Files.createDirectory(real.resolve("outside"));
        draft(workspace.resolve("skill-drafts/my-draft"));
    }

    @AfterEach
    void resetTenant() {
        CwdContext.reset();
    }

    @Test
    void packageSkill_validDraft_returnsWhatTheDeliveryToolNeeds() throws Exception {
        Map<String, Object> result = invoke(workspace, Map.of("skill_dir", "skill-drafts/my-draft"));

        Path file = workspace.resolve("skill-drafts/demo.skill");
        assertThat(result).containsEntry("success", true).containsEntry("path", file.toString())
                .containsEntry("name", "demo").containsEntry("size", Files.size(file));
        assertThat(String.valueOf(result.get("next_step"))).contains("send_file_to_user", "Save");
        assertThat(new SendFileToolkit(workspace).prepareFiles(result.get("path"), null))
                .containsEntry("success", true);
        Path skill = SkillPackages.unpack(file, Files.createDirectory(outside.resolve("staging")));
        assertThat(SkillPackages.readManifest(skill).description()).isEqualTo("A demo.");
    }

    @Test
    void packageSkill_tenantRootBound_replacesTheWorkspace() throws Exception {
        draft(outside.resolve("tenant-draft"));
        CwdContext.setTenantRoot(outside.toString());

        assertThat(invoke(workspace, Map.of("skill_dir", "tenant-draft")))
                .containsEntry("path", outside.resolve("demo.skill").toString());
        assertThat(code(invoke(workspace, Map.of("skill_dir", "skill-drafts/my-draft"))))
                .isEqualTo("DIRECTORY_UNAVAILABLE");
    }

    @Test
    void packageSkill_workspaceReachedThroughALink_keepsTheSpellingOfTheWorkspace() throws Exception {
        Path link = outside.resolve("link");
        link(link, workspace);
        CwdContext.setTenantRoot(workspace.toString());

        assertThat(invoke(link, Map.of("skill_dir", "skill-drafts/my-draft")))
                .containsEntry("path", link.resolve("skill-drafts/demo.skill").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {".", "..", "../outside", "skill-drafts/../..", "skill-drafts/my-draft/SKILL.md", "a\0b"})
    void packageSkill_pathThatIsNoDraftDirectory_isForbidden(String path) throws Exception {
        assertThat(code(invoke(workspace, Map.of("skill_dir", path)))).isEqualTo("FORBIDDEN_PATH");
    }

    @Test
    void packageSkill_absolutePathOrLinkOut_isForbidden() throws Exception {
        draft(outside.resolve("draft"));
        link(workspace.resolve("link"), outside.resolve("draft"));

        assertThat(code(invoke(workspace, Map.of("skill_dir", workspace.resolve("skill-drafts/my-draft").toString()))))
                .isEqualTo("FORBIDDEN_PATH");
        assertThat(code(invoke(workspace, Map.of("skill_dir", "link")))).isEqualTo("FORBIDDEN_PATH");
        assertThat(outside.resolve("demo.skill")).doesNotExist();
    }

    @Test
    void packageSkill_missingArgumentOrDirectory_isReported() throws Exception {
        assertThat(code(invoke(workspace, Map.of("skill_dir", " ")))).isEqualTo("INVALID_ARGUMENT");
        assertThat(code(invoke(workspace, Map.of("skill_dir", "missing")))).isEqualTo("DIRECTORY_UNAVAILABLE");
    }

    @Test
    void packageSkill_invalidDraft_returnsCodeAndMessageOfTheValidator() throws Exception {
        Files.writeString(workspace.resolve("skill-drafts/my-draft/SKILL.md"), "---\nname: demo\n---\n");

        Map<String, Object> result = invoke(workspace, Map.of("skill_dir", "skill-drafts/my-draft"));

        assertThat(code(result)).isEqualTo("SKILL_INVALID_METADATA");
        assertThat(String.valueOf(result.get("error"))).contains("description");
    }

    private static void draft(Path directory) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("SKILL.md"), SKILL);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> invoke(Path workspace, Map<String, Object> input) throws Exception {
        Tool tool = new PackageSkillToolProvider().createTools(new HarnessToolContext(workspace, Map.of(), null))
                .get(0);
        return (Map<String, Object>) tool.invoke(input);
    }

    private static Object code(Map<String, Object> result) {
        assertThat(result).containsEntry("success", false);
        return ((Map<?, ?>) result.get("error")).get("code");
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }
    }
}
