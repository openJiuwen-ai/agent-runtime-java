/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.autoconfigure;

import com.openjiuwen.service.protocol.rest.controller.RestAgentController;
import com.openjiuwen.service.protocol.rest.controller.RestEventController;
import com.openjiuwen.service.protocol.rest.transport.RestExchange;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.time.Duration;

/**
 * Independent Servlet MVC entry points over the host's RuntimeEngine.
 *
 * @since 0.1.6
 */
@AutoConfiguration(afterName = "com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration")
@ConditionalOnBean(RuntimeEngine.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "openjiuwen.service.ingress", havingValue = "custom-rest", matchIfMissing = true)
@ConditionalOnProperty(name = {"openjiuwen.service.engine.enabled", "openjiuwen.service.engine.rest.enabled"},
        havingValue = "true", matchIfMissing = true)
public class RestProtocolAutoConfiguration {
    static final String PREFIX = "openjiuwen.service.engine.rest.";

    @Bean
    RestBindings restBindings(Environment env, BeanFactory beans) {
        return new RestBindings(env, beans);
    }

    @Bean
    RestExchange restExchange(ObjectProvider<FineGrainedAuthorizer> policy, Environment env) {
        return new RestExchange(EntryAccess.policy(policy.getIfAvailable(), env::getProperty),
                env.getProperty(PREFIX + "timeout", Duration.class, Duration.ofSeconds(60)));
    }

    @Bean
    @Conditional(NoLegacyQueryPath.class)
    @ConditionalOnProperty(name = PREFIX + "post.enabled", havingValue = "true", matchIfMissing = true)
    RestAgentController restAgentController(RuntimeEngine engine, RestBindings bindings, RestExchange exchange) {
        return new RestAgentController(engine, bindings, exchange);
    }

    @Bean
    @ConditionalOnProperty(name = PREFIX + "events.enabled", havingValue = "true", matchIfMissing = true)
    RestEventController restEventController(RuntimeEngine engine, RestBindings bindings, RestExchange exchange) {
        return new RestEventController(engine, bindings, exchange);
    }

    private static final class NoLegacyQueryPath implements org.springframework.context.annotation.Condition {
        @Override
        public boolean matches(org.springframework.context.annotation.ConditionContext context,
                org.springframework.core.type.AnnotatedTypeMetadata metadata) {
            return !StringUtils.hasText(context.getEnvironment()
                    .getProperty("openjiuwen.service.custom-rest.query-path"));
        }
    }
}
