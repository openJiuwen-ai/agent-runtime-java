/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Context tests for {@link HeartbeatAutoConfiguration}.
 *
 * @since 0.1.6
 */
class HeartbeatAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(HeartbeatAutoConfiguration.class));

    @Test
    void contextRunner_defaults_loadHeartbeatBeans() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(HeartbeatJobStore.class);
            assertThat(context).hasSingleBean(HeartbeatExecutionClient.class);
            assertThat(context).hasSingleBean(HeartbeatScheduler.class);
            assertThat(context).hasSingleBean(HeartbeatJobService.class);
            assertThat(context).hasSingleBean(HeartbeatJobMethodHandler.class);
        });
    }

    @Test
    void contextRunner_disabled_createsNoBeans() {
        runner.withPropertyValues("openjiuwen.service.heartbeat.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(HeartbeatScheduler.class);
            assertThat(context).doesNotHaveBean(HeartbeatJobService.class);
        });
    }

    @Test
    void contextRunner_userExecutionClient_wins() {
        runner.withUserConfiguration(CustomClientConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(HeartbeatExecutionClient.class);
            assertThat(context.getBean(HeartbeatExecutionClient.class))
                    .isInstanceOf(CustomHeartbeatExecutionClient.class);
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomClientConfiguration {
        @Bean
        HeartbeatExecutionClient customHeartbeatExecutionClient() {
            return new CustomHeartbeatExecutionClient();
        }
    }

    static class CustomHeartbeatExecutionClient implements HeartbeatExecutionClient {
        @Override
        public boolean isSessionBusy(String sessionId) {
            return false;
        }

        @Override
        public void dispatch(HeartbeatExecutionRequest request, HeartbeatExecutionCallback callback) {
            callback.onFinished(request.runId(), "succeeded", null);
        }

        @Override
        public boolean cancel(String runId) {
            return true;
        }
    }
}
