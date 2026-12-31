/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.runtime.cron.CronTenantIdentity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Tests the personal-edition cron project gate.
 *
 * @since 2026-12-25
 */
class FileCronProjectGateTest {
    private static final CronTenantIdentity ANONYMOUS = new CronTenantIdentity("", "", "");

    @Test
    void isAllowed_hiddenProjectInRegistry_returnsFalse(@TempDir Path dataDirectory) throws Exception {
        Path resources = dataDirectory.resolve("agent").resolve("lifecycle").resolve("resources");
        Files.createDirectories(resources);
        Path registry = dataDirectory.resolve("profile").resolve("agent").resolve("projects.json");
        Files.createDirectories(registry.getParent());
        Files.writeString(registry, "{\"projects\":[{\"project_id\":\"p1\",\"hidden\":true}]}");
        FileCronProjectGate gate = new FileCronProjectGate(dataDirectory);

        assertThat(gate.isAllowed("p1", ANONYMOUS)).isFalse();
    }

    @Test
    void isAllowed_blockedLifecycleState_returnsFalse(@TempDir Path dataDirectory) throws Exception {
        Path resources = dataDirectory.resolve("agent").resolve("lifecycle").resolve("resources");
        Files.createDirectories(resources);
        Files.writeString(resources.resolve("project_p2.json"), "{\"blocked\":true}");
        FileCronProjectGate gate = new FileCronProjectGate(dataDirectory);

        assertThat(gate.isAllowed("p2", ANONYMOUS)).isFalse();
    }

    @Test
    void isAllowed_visibleProjectAndDefaults_returnsTrue(@TempDir Path dataDirectory) {
        FileCronProjectGate gate = new FileCronProjectGate(dataDirectory);

        assertThat(gate.isAllowed("p3", ANONYMOUS)).isTrue();
        assertThat(gate.isAllowed("default", ANONYMOUS)).isTrue();
    }
}
