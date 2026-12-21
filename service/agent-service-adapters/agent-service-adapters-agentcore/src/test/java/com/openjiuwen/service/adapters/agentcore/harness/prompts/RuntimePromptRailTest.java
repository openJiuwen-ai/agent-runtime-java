/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * Tests the runtime section of the system prompt and the registry that feeds it.
 */
class RuntimePromptRailTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final Instant INSTANT = Instant.parse("2026-12-18T02:30:00Z");

    @AfterEach
    void clearRegistry() {
        RuntimePromptContextRegistry.clear();
    }

    @Test
    void promptCarriesTheClockAndEveryRuntimeValue() {
        RuntimePromptRail rail = new RuntimePromptRail(Clock.fixed(INSTANT, ZONE), ZONE);
        RuntimePromptContext context = new RuntimePromptContext("session-1", "demo-model",
                List.of("demo-model", "other-model"), "agent", "work", "zh-CN", "web",
                Path.of("project"), Path.of("workspace"), Path.of("config"), Path.of("skills"));

        String prompt = rail.buildPrompt(context);

        assertThat(prompt).contains("- 当前日期：2026-12-18")
                .contains("- 当前时间：10:30")
                .contains("- 当前时区：Asia/Shanghai")
                .contains("- 当前模型：demo-model")
                .contains("- 可用模型：demo-model, other-model")
                .contains("- 当前模式：agent")
                .contains("- 当前工作模式：work")
                .contains("- 当前语言：zh-CN")
                .contains("- 当前渠道：web")
                .contains("- 当前会话：session-1")
                .contains(Path.of("project").toAbsolutePath().normalize().toString());
    }

    @Test
    void availableModelsFallBackToTheActiveModel() {
        RuntimePromptRail rail = new RuntimePromptRail(Clock.fixed(INSTANT, ZONE), ZONE);
        RuntimePromptContext context = new RuntimePromptContext("session-1", "demo-model", List.of(),
                null, null, null, null, null, null, null, null);

        assertThat(rail.buildPrompt(context)).contains("- 可用模型：demo-model");
    }

    /**
     * A {@code Path} cannot hold a line feed or a carriage return on Windows, so the line break that
     * {@code safePath} removes cannot be constructed there. The test asserts the replacement on the platform
     * that allows it and records the platform limit elsewhere.
     */
    @Test
    void lineBreaksInPathsCannotInjectPromptLines() {
        RuntimePromptRail rail = new RuntimePromptRail(Clock.fixed(INSTANT, ZONE), ZONE);
        Path withBreak = pathWithLineBreakOrNull("line1", "line2");
        if (withBreak == null) {
            // Windows rejects the path; the guard is redundant there and nothing can be constructed.
            assertThat(rail.buildPrompt(contextWithProject(Path.of("project")))).contains("project");
            return;
        }
        RuntimePromptContext context = new RuntimePromptContext("session-1", "demo-model", List.of(),
                null, null, null, null, withBreak, null, null, null);

        assertThat(rail.buildPrompt(context)).contains("line1 line2").doesNotContain("line1\nline2");
    }

    private static Path pathWithLineBreakOrNull(String head, String tail) {
        try {
            return Path.of(head + "\n" + tail);
        } catch (java.nio.file.InvalidPathException rejected) {
            return null;
        }
    }

    private static RuntimePromptContext contextWithProject(Path project) {
        return new RuntimePromptContext("session-1", "demo-model", List.of(),
                null, null, null, null, project, null, null, null);
    }

    @Test
    void prioritiesKeepRuntimeBeforeResponseRules() {
        assertThat(new RuntimePromptRail().priority()).isEqualTo(5);
        assertThat(new ResponsePromptRail().priority()).isEqualTo(6);
        assertThat(RuntimePromptRail.MESSAGE_NAME).isEqualTo("jiuwenswarm.runtime");
        assertThat(ResponsePromptRail.MESSAGE_NAME).isEqualTo("jiuwenswarm.response");
    }

    @Test
    void contextAppliesDefaultsToBlankValues() {
        RuntimePromptContext context = new RuntimePromptContext(" ", "", List.of(" a ", "a", "", " b "), "",
                null, " ", null, null, null, null, null);

        assertThat(context.sessionId()).isEqualTo("unknown");
        assertThat(context.model()).isEqualTo("unknown");
        assertThat(context.availableModels()).containsExactly("a", "b");
        assertThat(context.mode()).isEqualTo("agent");
        assertThat(context.workMode()).isEqualTo("work");
        assertThat(context.language()).isEqualTo("zh-CN");
        assertThat(context.channel()).isEqualTo("web");
        assertThat(context.projectDirectory()).isEqualTo(Path.of(".").toAbsolutePath().normalize());
    }

    @Test
    void registryStoresReplacesAndRemovesAContext() {
        RuntimePromptContext first = context("session-1", "model-a");
        RuntimePromptContext second = context("session-1", "model-b");

        RuntimePromptContextRegistry.put(first);
        RuntimePromptContextRegistry.put(second);
        RuntimePromptContextRegistry.put(null);

        assertThat(RuntimePromptContextRegistry.get(" session-1 ")).contains(second);
        RuntimePromptContextRegistry.remove("session-1");
        assertThat(RuntimePromptContextRegistry.get("session-1")).isEmpty();
    }

    @Test
    void registryResolvesAMemberConversationToItsParent() {
        RuntimePromptContext parent = context("session-1", "model-a");
        RuntimePromptContextRegistry.put(parent);

        Optional<RuntimePromptContext> resolved = RuntimePromptContextRegistry.get("session-1-team-member-7");

        assertThat(resolved).contains(parent);
        assertThat(RuntimePromptContextRegistry.get("session-10-team-member-7")).isEmpty();
        assertThat(RuntimePromptContextRegistry.get(null)).isEmpty();
        assertThat(RuntimePromptContextRegistry.get(" ")).isEmpty();
    }

    @Test
    void clearRemovesEveryContext() {
        RuntimePromptContextRegistry.put(context("session-1", "model-a"));

        RuntimePromptContextRegistry.clear();

        assertThat(RuntimePromptContextRegistry.get("session-1")).isEmpty();
    }

    @Test
    void promptTemplatesAreStableProductText() {
        assertThat(HarnessPromptTemplates.identityAndTaskExecution()).startsWith("# 身份")
                .contains("JiuwenSwarm");
        assertThat(HarnessPromptTemplates.responseRules()).startsWith("# 输入说明")
                .contains("# 输出规则")
                .contains("send_file_to_user");
    }

    private static RuntimePromptContext context(String sessionId, String model) {
        return new RuntimePromptContext(sessionId, model, List.of(), null, null, null, null, null, null, null, null);
    }
}
