/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the slot key follows the rules of the Python agent cache key: the defaults of a blank
 * channel and mode, the two work modes, and a project directory that is absolute and ignores its case.
 */
class AgentSlotKeyTest {

    @Test
    void aBlankChannelIsDefaultAndABlankModeIsAgent() {
        assertThat(AgentSlotKey.of(null, null, null, null)).isEqualTo("default:agent:work:");
        assertThat(AgentSlotKey.of(" ", " ", " ", " ")).isEqualTo("default:agent:work:");
        assertThat(AgentSlotKey.of("web", "code", "code", "")).isEqualTo("web:code:code:");
    }

    @Test
    void theWorkModeIsCodeOrWork() {
        assertThat(AgentSlotKey.of("web", "agent", "CODE", "").split(":")[2]).isEqualTo("code");
        assertThat(AgentSlotKey.of("web", "agent", "plan", "").split(":")[2]).isEqualTo("work");
        assertThat(AgentSlotKey.of("web", "agent", "", "").split(":")[2]).isEqualTo("work");
    }

    @Test
    void theProjectDirectoryIsAbsoluteAndIgnoresItsCase() {
        Path base = Path.of("slot-key-project").toAbsolutePath();
        String upper = AgentSlotKey.of("web", "agent", "work", base.resolve("Project-A").toString());
        String lower = AgentSlotKey.of("web", "agent", "work",
                base.resolve("project-a").normalize().toString());

        assertThat(upper).isEqualTo(lower);
        assertThat(upper).endsWith("project-a");
        assertThat(AgentSlotKey.of("web", "agent", "work", base.resolve("project-a").resolve("..")
                .resolve("project-a").toString())).isEqualTo(lower);
    }
}
