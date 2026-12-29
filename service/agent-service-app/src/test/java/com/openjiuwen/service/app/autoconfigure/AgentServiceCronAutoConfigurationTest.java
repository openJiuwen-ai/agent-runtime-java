/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.GatewayCronAutoConfiguration;
import com.openjiuwen.service.app.cron.AgentServiceCronExecutionClient;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Context tests for {@link AgentServiceCronAutoConfiguration}.
 *
 * @since 0.1.5
 */
class AgentServiceCronAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentServiceCronAutoConfiguration.class,
                    GatewayCronAutoConfiguration.class));

    @Test
    void contextRunner_orchestratorPresent_bindsAgentServiceAdapter() {
        runner.withUserConfiguration(OrchestratorConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CronExecutionClient.class);
            assertThat(context.getBean(CronExecutionClient.class))
                    .isInstanceOf(AgentServiceCronExecutionClient.class);
        });
    }

    @Test
    void contextRunner_orchestratorAbsent_fallsBackToLocalClient() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CronExecutionClient.class);
            assertThat(context.getBean(CronExecutionClient.class).getClass().getSimpleName())
                    .isEqualTo("LocalCronExecutionClient");
        });
    }

    @Test
    void contextRunner_featureDisabled_createsNoClient() {
        runner.withPropertyValues("openjiuwen.runtime.cron.enabled=false")
                .withUserConfiguration(OrchestratorConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(CronExecutionClient.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class OrchestratorConfiguration {
        @Bean
        ServeOrchestrator serveOrchestrator() {
            return new ServeOrchestrator() {
                @Override
                public QueryResponse query(ServeRequest request) {
                    return new QueryResponse("ok", request.getConversationId());
                }

                @Override
                public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
                    throw new UnsupportedOperationException("stream not used in test");
                }

                @Override
                public void cancelActive(String conversationId) {
                    throw new UnsupportedOperationException("cancel not used in test");
                }

                @Override
                public void resetConversation(String conversationId) {
                    throw new UnsupportedOperationException("reset not used in test");
                }
            };
        }
    }
}
