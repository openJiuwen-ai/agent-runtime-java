/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * Asserts the two path sets the request resolution produces (design D9, D11, section 5.15): the personal
 * edition keeps the paths it has always had, the enterprise edition places both below the tenant's
 * {@code profile_} directory.
 *
 * @since 2026-12-21
 */
class SessionPathsTest {

    @TempDir
    Path dataRoot;

    @Test
    void personal_sessionsRootIsTheFixedAgentDirectory() {
        SessionPaths paths = SessionPaths.personal(dataRoot);

        assertThat(paths.sessionsRoot()).isEqualTo(dataRoot.resolve("agent").resolve("sessions-java"));
    }

    @Test
    void personal_projectsFileIsTheOneSharedWithPython() {
        SessionPaths paths = SessionPaths.personal(dataRoot);

        assertThat(paths.projectsFile())
                .isEqualTo(dataRoot.resolve("profile").resolve("agent").resolve("projects.json"));
    }

    @Test
    void enterprise_bothPathsLiveUnderTheTenantDirectory() {
        String tenantKey = "1f737a68127c94c22853e48c699c3a3a";
        SessionPaths paths = SessionPaths.enterprise(dataRoot, tenantKey);
        Path tenantAgentRoot = dataRoot.resolve("profile").resolve("profile_" + tenantKey).resolve("agent");

        assertThat(paths.sessionsRoot()).isEqualTo(tenantAgentRoot.resolve("sessions-java"));
        assertThat(paths.projectsFile()).isEqualTo(tenantAgentRoot.resolve("projects.json"));
    }

    @Test
    void enterprise_pathsStayBelowTheProfileDirectory() {
        String tenantKey = "1f737a68127c94c22853e48c699c3a3a";
        Path profileRoot = dataRoot.resolve("profile").normalize();

        SessionPaths paths = SessionPaths.enterprise(dataRoot, tenantKey);

        // The key is a 32-character hex digest, so the paths cannot escape the shared volume mount point.
        assertThat(paths.sessionsRoot().normalize().startsWith(profileRoot)).isTrue();
        assertThat(paths.projectsFile().normalize().startsWith(profileRoot)).isTrue();
    }

    @Test
    void personal_hasNoProfilePrefixInTheSessionRoot() {
        SessionPaths paths = SessionPaths.personal(dataRoot);

        assertThat(paths.sessionsRoot().toString()).doesNotContain("profile_");
    }

    @Test
    void differentTenants_resolveToDifferentDirectories() {
        SessionPaths first = SessionPaths.enterprise(dataRoot, "1f737a68127c94c22853e48c699c3a3a");
        SessionPaths second = SessionPaths.enterprise(dataRoot, "c0ea51057a95d70f1d7fb176ffcb3914");

        assertThat(first.sessionsRoot()).isNotEqualTo(second.sessionsRoot());
        assertThat(first.projectsFile()).isNotEqualTo(second.projectsFile());
        assertThat(first.workspaceRoot()).isNotEqualTo(second.workspaceRoot());
    }

    @Test
    void personal_workspaceRootFollowsThePythonLayout() {
        SessionPaths paths = SessionPaths.personal(dataRoot);

        assertThat(paths.workspaceRoot()).isEqualTo(dataRoot.resolve("profile").resolve("agent").resolve("workspace"));
    }

    @Test
    void enterprise_workspaceRootLivesBesideTheSessions() {
        String tenantKey = "1f737a68127c94c22853e48c699c3a3a";
        SessionPaths paths = SessionPaths.enterprise(dataRoot, tenantKey);
        Path tenantAgentRoot = dataRoot.resolve("profile").resolve("profile_" + tenantKey).resolve("agent");

        assertThat(paths.workspaceRoot()).isEqualTo(tenantAgentRoot.resolve("workspace"));
        assertThat(paths.workspaceRoot().normalize().startsWith(dataRoot.resolve("profile"))).isTrue();
    }
}
