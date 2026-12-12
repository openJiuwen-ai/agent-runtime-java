/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.engine;

import com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行引擎 Custom REST 入口的装配：默认提供；应用仍配置原有 Custom REST 处理器时不提供，
 * 因为两者映射同一路径。
 *
 * @since 0.1.6
 */
class CustomRestEngineControllerTest {
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RuntimeEngineAutoConfiguration.class))
            .withUserConfiguration(CustomRestEngineController.class);

    @Test
    void contextWithoutLegacyHandler_registersEngineEntry() {
        // When
        runner.run(context -> {
            // Then
            assertThat(context).hasSingleBean(CustomRestEngineController.class);
            assertThat(context).hasBean("runtimeEngine");
        });
    }

    @Test
    void contextWithLegacyHandlerPath_leavesPathToLegacyHandler() {
        // Given
        WebApplicationContextRunner legacy = runner.withPropertyValues(
                "openjiuwen.service.custom-rest.query-path=/v1/{project_id}/agents/{agent_id}"
                        + "/conversations/{conversation_id}");

        // When
        legacy.run(context -> {
                    // Then
                    assertThat(context).doesNotHaveBean(CustomRestEngineController.class);
                    assertThat(context).hasBean("runtimeEngine");
                });
    }
}
