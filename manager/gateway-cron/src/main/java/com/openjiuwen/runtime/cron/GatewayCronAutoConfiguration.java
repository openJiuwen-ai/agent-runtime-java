/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;

import java.time.Clock;

import javax.sql.DataSource;

/**
 * Auto-configuration for the enterprise cron control plane.
 *
 * <p>Activates when {@code openjiuwen.runtime.cron.enabled=true} (default).
 * Repositories require a {@link DataSource} bound to the existing Gateway
 * enterprise database containing the Python {@code cron_job} and
 * {@code cron_policy} tables.</p>
 *
 * @since 0.1.5
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration"
})
@EnableConfigurationProperties(GatewayCronProperties.class)
@ConditionalOnProperty(prefix = "openjiuwen.runtime.cron", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class GatewayCronAutoConfiguration {
    /**
     * Provides the system UTC clock for cron timestamps.
     *
     * @return clock bean
     */
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock cronClock() {
        return Clock.systemUTC();
    }

    /**
     * Provides optional Redis support when {@code redis-url} is configured.
     *
     * @param properties cron properties
     * @return Jedis-backed Redis support
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("'${openjiuwen.runtime.cron.redis-url:}' != ''")
    @ConditionalOnMissingBean
    public CronRedisSupport cronRedisSupport(GatewayCronProperties properties) {
        return new JedisCronRedisSupport(properties.getRedisUrl());
    }

    /**
     * Provides the live SSE hub.
     *
     * @param properties cron properties
     * @param redisProvider optional Redis support
     * @return live hub
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public CronLiveHub cronLiveHub(GatewayCronProperties properties,
            ObjectProvider<CronRedisSupport> redisProvider) {
        return new CronLiveHub(properties.getLiveReplayCapacity(), redisProvider.getIfAvailable(),
                properties.getRedisKeyPrefix(), "");
    }

    /**
     * Provides the fallback AgentServer execution client.
     *
     * @return execution client
     */
    @Bean
    @ConditionalOnMissingBean
    public CronExecutionClient cronExecutionClient() {
        return new LocalCronExecutionClient();
    }

    /**
     * Provides the fallback push dispatcher.
     *
     * @return push dispatcher
     */
    @Bean
    @ConditionalOnMissingBean
    public CronPushDispatcher cronPushDispatcher() {
        return new LoggingCronPushDispatcher();
    }

    /**
     * Provides the fallback model resolver.
     *
     * @return model resolver
     */
    @Bean
    @ConditionalOnMissingBean
    public CronModelResolver cronModelResolver() {
        return new PassThroughCronModelResolver();
    }

    /**
     * Provides the fallback project execution gate.
     *
     * @return project gate
     */
    @Bean
    @ConditionalOnMissingBean
    public CronProjectGate cronProjectGate() {
        return new AllowAllCronProjectGate();
    }

    /**
     * Provides the JDBC cron job repository.
     *
     * @param dataSource gateway database data source
     * @return cron job repository
     */
    @Bean
    @ConditionalOnBean(DataSource.class)
    @ConditionalOnMissingBean
    public CronJobRepository cronJobRepository(DataSource dataSource) {
        return new JdbcCronJobRepository(dataSource);
    }

    /**
     * Provides the JDBC cron policy repository.
     *
     * @param dataSource gateway database data source
     * @return cron policy repository
     */
    @Bean
    @ConditionalOnBean(DataSource.class)
    @ConditionalOnMissingBean
    public CronPolicyRepository cronPolicyRepository(DataSource dataSource) {
        return new JdbcCronPolicyRepository(dataSource);
    }

    /**
     * Provides the per-user cron policy service.
     *
     * @param repository policy repository
     * @param clock cron clock
     * @return policy service
     */
    @Bean
    @ConditionalOnBean(CronPolicyRepository.class)
    @ConditionalOnMissingBean
    public CronPolicyService cronPolicyService(CronPolicyRepository repository, Clock clock) {
        return new CronPolicyService(repository, clock);
    }

    /**
     * Provides the scheduler; its {@code SmartLifecycle} starts the tick loop.
     *
     * @param context application context providing the scheduler dependencies
     * @return scheduler
     */
    @Bean
    @ConditionalOnBean(CronJobRepository.class)
    @ConditionalOnMissingBean
    public CronScheduler cronScheduler(ApplicationContext context) {
        CronJobRepository repository = context.getBean(CronJobRepository.class);
        CronExecutionClient executionClient = context.getBean(CronExecutionClient.class);
        CronPushDispatcher pushDispatcher = context.getBean(CronPushDispatcher.class);
        CronLiveHub liveHub = context.getBean(CronLiveHub.class);
        GatewayCronProperties properties = context.getBean(GatewayCronProperties.class);
        Clock clock = context.getBean(Clock.class);
        CronRedisSupport redisSupport = context.getBeanProvider(CronRedisSupport.class).getIfAvailable();
        return new CronScheduler(repository, executionClient, pushDispatcher, liveHub, properties, clock,
                redisSupport, properties.getRedisKeyPrefix());
    }

    /**
     * Provides the cron job service.
     *
     * @param context application context providing the cron service dependencies
     * @return job service
     */
    @Bean
    @ConditionalOnBean({CronJobRepository.class, CronPolicyService.class, CronScheduler.class})
    @ConditionalOnMissingBean
    public CronJobService cronJobService(ApplicationContext context) {
        CronJobRepository repository = context.getBean(CronJobRepository.class);
        CronPolicyService policyService = context.getBean(CronPolicyService.class);
        CronScheduler scheduler = context.getBean(CronScheduler.class);
        Clock clock = context.getBean(Clock.class);
        CronModelResolver modelResolver = context.getBean(CronModelResolver.class);
        CronProjectGate projectGate = context.getBean(CronProjectGate.class);
        GatewayCronProperties properties = context.getBean(GatewayCronProperties.class);
        return new CronJobService(repository, policyService, scheduler, clock, modelResolver, projectGate,
                properties.isEnterprise());
    }

    /**
     * Provides the Gateway WebSocket method dispatcher for cron.job.*.
     *
     * @param service cron job service
     * @param properties cron properties, whose {@code enterprise} flag selects the identity rules
     * @return method dispatcher
     */
    @Bean
    @ConditionalOnBean(CronJobService.class)
    @ConditionalOnMissingBean
    public CronJobMethodDispatcher cronJobMethodDispatcher(CronJobService service,
            GatewayCronProperties properties) {
        return new CronJobMethodDispatcher(service, properties.isEnterprise());
    }

    /**
     * Provides the HTTP controller.
     *
     * @param service job service
     * @param policyService policy service
     * @param liveHub live hub
     * @param properties cron properties
     * @return controller
     */
    @Bean
    @ConditionalOnBean(CronJobService.class)
    @ConditionalOnMissingBean
    public CronJobController cronJobController(CronJobService service, CronPolicyService policyService,
            CronLiveHub liveHub, GatewayCronProperties properties) {
        return new CronJobController(service, policyService, liveHub, properties);
    }
}
