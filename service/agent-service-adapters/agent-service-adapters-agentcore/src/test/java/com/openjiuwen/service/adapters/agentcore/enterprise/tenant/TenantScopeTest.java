/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseRequestScope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * Verifies the per-request tenant binding: the workspace layout is created, the cwd context carries the
 * tenant root for the duration of the request, and the thread is restored afterwards (design D4).
 */
class TenantScopeTest {

    @AfterEach
    void restoreCwdContext() {
        CwdContext.reset();
    }

    @Test
    void openCreatesTheWorkspaceLayoutAndBindsTheRoot(@TempDir Path temp) {
        Path workspace = temp.resolve("workspace");
        try (EnterpriseRequestScope scope = TenantScope.open(workspace)) {
            assertThat(workspace).isDirectory();
            assertThat(workspace.resolve("projects")).isDirectory();
            assertThat(workspace.resolve("memory")).isDirectory();
            assertThat(CwdContext.getTenantRoot()).isEqualTo(workspace.toAbsolutePath().normalize().toString());
        }
        assertThat(CwdContext.getTenantRoot()).isNull();
    }

    @Test
    void aNestedScopeRestoresTheOuterBinding(@TempDir Path temp) {
        Path outer = temp.resolve("outer-workspace");
        Path inner = temp.resolve("inner-workspace");
        try (EnterpriseRequestScope outerScope = TenantScope.open(outer)) {
            try (EnterpriseRequestScope innerScope = TenantScope.open(inner)) {
                assertThat(CwdContext.getTenantRoot()).isEqualTo(inner.toAbsolutePath().normalize().toString());
            }
            assertThat(CwdContext.getTenantRoot()).isEqualTo(outer.toAbsolutePath().normalize().toString());
        }
        assertThat(CwdContext.getTenantRoot()).isNull();
    }

    @Test
    void closingTwiceKeepsTheFirstRestore(@TempDir Path temp) {
        TenantScope scope = TenantScope.open(temp.resolve("workspace"));
        scope.close();
        scope.close();
        assertThat(CwdContext.getTenantRoot()).isNull();
    }

    @Test
    void aPathInsideTheWorkspaceIsWithinTheTenantRoot(@TempDir Path temp) {
        Path workspace = temp.resolve("workspace");
        try (EnterpriseRequestScope ignored = TenantScope.open(workspace)) {
            assertThat(CwdContext.isWithinTenantRoot(workspace.resolve("projects").resolve("session-1"))).isTrue();
            assertThat(CwdContext.isWithinTenantRoot(temp.resolve("elsewhere"))).isFalse();
        }
    }

    @Test
    void aMissingWorkspaceRootIsRefused() {
        assertThatNullPointerException().isThrownBy(() -> TenantScope.open(null));
    }
}
