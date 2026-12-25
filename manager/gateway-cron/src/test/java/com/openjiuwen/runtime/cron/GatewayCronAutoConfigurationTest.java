/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Context tests for {@link GatewayCronAutoConfiguration}.
 *
 * @since 0.1.5
 */
class GatewayCronAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GatewayCronAutoConfiguration.class))
            .withUserConfiguration(TestDataSourceConfiguration.class);

    @Test
    void contextRunner_defaults_loadAllCronBeans() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CronJobRepository.class);
            assertThat(context).hasSingleBean(CronPolicyRepository.class);
            assertThat(context).hasSingleBean(CronPolicyService.class);
            assertThat(context).hasSingleBean(CronScheduler.class);
            assertThat(context).hasSingleBean(CronJobService.class);
            assertThat(context).hasSingleBean(CronJobController.class);
            assertThat(context).hasSingleBean(CronLiveHub.class);
            assertThat(context.getBean(CronExecutionClient.class)).isInstanceOf(LocalCronExecutionClient.class);
        });
    }

    @Test
    void contextRunner_featureDisabled_createsNoCronBeans() {
        runner.withPropertyValues("openjiuwen.runtime.cron.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(CronJobService.class);
            assertThat(context).doesNotHaveBean(CronScheduler.class);
            assertThat(context).doesNotHaveBean(CronJobController.class);
        });
    }

    @Test
    void contextRunner_userExecutionClient_winsOverFallback() {
        runner.withUserConfiguration(CustomClientConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CronExecutionClient.class);
            assertThat(context.getBean(CronExecutionClient.class)).isInstanceOf(CustomCronExecutionClient.class);
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestDataSourceConfiguration {
        @Bean
        DataSource dataSource() {
            return CronTestSupport.newDataSource();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomClientConfiguration {
        @Bean
        CronExecutionClient customCronExecutionClient() {
            return new CustomCronExecutionClient();
        }
    }

    static class CustomCronExecutionClient implements CronExecutionClient {
        @Override
        public CronExecutionSession openSession(CronExecutionRequest request) {
            return new CronExecutionSession("custom-session", false, false);
        }

        @Override
        public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
            return CronExecutionResult.success("custom");
        }
    }
}
