/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

/**
 * Verifies the enterprise directory layout and the tenant key checks.
 */
class EnterprisePathsTest {

    private static final String KEY = "1f737a68127c94c22853e48c699c3a3a";

    @Test
    void theTenantDirectoriesNestUnderProfile() {
        Path dataRoot = Path.of("data");
        assertThat(EnterprisePaths.tenantProfileDirectory(dataRoot, KEY).toString())
                .isEqualTo(Path.of("data", "profile", "profile_" + KEY).toString());
        assertThat(EnterprisePaths.tenantAgentRoot(dataRoot, KEY).toString())
                .isEqualTo(Path.of("data", "profile", "profile_" + KEY, "agent").toString());
        assertThat(EnterprisePaths.tenantWorkspaceRoot(dataRoot, KEY).toString())
                .isEqualTo(Path.of("data", "profile", "profile_" + KEY, "agent", "workspace").toString());
    }

    @Test
    void aBlankTenantKeyIsRefused() {
        assertThatIllegalArgumentException().isThrownBy(() -> EnterprisePaths.tenantAgentRoot(Path.of("data"), " "));
    }

    @Test
    void aTenantKeyWithPathSyntaxIsRefused() {
        assertThatIllegalArgumentException().isThrownBy(() -> EnterprisePaths.tenantWorkspaceRoot(Path.of("data"),
                "../elsewhere"));
        assertThatIllegalArgumentException().isThrownBy(() -> EnterprisePaths.tenantAgentRoot(Path.of("data"), "a/b"));
        assertThatIllegalArgumentException().isThrownBy(() -> EnterprisePaths.tenantWorkspaceRoot(Path.of("data"),
                "a\\b"));
    }

    @Test
    void aMissingTenantKeyIsRefused() {
        assertThatNullPointerException().isThrownBy(() -> EnterprisePaths.tenantAgentRoot(Path.of("data"), null));
    }
}
