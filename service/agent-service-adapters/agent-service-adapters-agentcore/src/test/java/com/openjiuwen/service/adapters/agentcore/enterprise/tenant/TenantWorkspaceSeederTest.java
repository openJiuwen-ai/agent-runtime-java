/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Verifies the port of the tenant workspace seeding: the template files are planted once, the language
 * picks the variant, and an existing file is never replaced.
 */
class TenantWorkspaceSeederTest {

    @TempDir
    Path workspace;

    @Test
    void theWorkspaceGetsTheTemplatesAndTheyAreNeverReplaced() throws IOException {
        Files.writeString(workspace.resolve("AGENT.md"), "mine");

        TenantWorkspaceSeeder.seed(workspace, "zh-CN");

        assertThat(Files.readString(workspace.resolve("AGENT.md"))).isEqualTo("mine");
        assertThat(workspace.resolve("IDENTITY.md")).exists();
        assertThat(workspace.resolve("SOUL.md")).exists();
        assertThat(workspace.resolve("USER.md")).exists();
        assertThat(workspace.resolve("memory/MEMORY.md")).exists();
        assertThat(Files.readString(workspace.resolve("IDENTITY.md"))).contains("身份");
    }

    @Test
    void theEnglishVariantIsChosenForOtherLanguages() throws IOException {
        TenantWorkspaceSeeder.seed(workspace, "en-US");

        assertThat(Files.readString(workspace.resolve("IDENTITY.md"))).doesNotContain("身份");
        assertThat(Files.readString(workspace.resolve("IDENTITY.md"))).isNotBlank();
    }
}
