/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.web;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.format.FormatterRegistry;
import org.springframework.web.method.annotation.RequestParamMethodArgumentResolver;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

/**
 * Spring MVC binding of path / query / header values with FastAPI (pydantic v2 lax mode) semantics: the
 * {@link PydanticScalarConverters} for booleans and integers, and the {@link PydanticRequestParamResolver}
 * around Spring's {@code @RequestParam} resolvers (empty values are not replaced by defaults; the last of repeated
 * values wins).
 *
 * @since 2026-12-18
 */
@Configuration
public class PydanticQueryBindingConfig implements WebMvcConfigurer {
    /**
     * Registers the pydantic scalar converters.
     *
     * @param registry converter registry
     */
    @Override
    public void addFormatters(FormatterRegistry registry) {
        PydanticScalarConverters.register(registry);
    }

    /**
     * Decorates the {@code @RequestParam} resolvers of the handler adapter once it is initialised.
     *
     * @return bean post-processor
     */
    @Bean
    public static BeanPostProcessor pydanticRequestParamPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof RequestMappingHandlerAdapter adapter) {
                    decorate(adapter);
                }
                return bean;
            }
        };
    }

    /**
     * Wraps every {@link RequestParamMethodArgumentResolver} of an initialised adapter in a
     * {@link PydanticRequestParamResolver} (idempotent).
     *
     * @param adapter initialised handler adapter
     */
    public static void decorate(RequestMappingHandlerAdapter adapter) {
        List<HandlerMethodArgumentResolver> current = adapter.getArgumentResolvers();
        if (current == null) {
            return;
        }
        List<HandlerMethodArgumentResolver> wrapped = new ArrayList<>(current.size());
        for (HandlerMethodArgumentResolver resolver : current) {
            wrapped.add(resolver instanceof RequestParamMethodArgumentResolver
                ? new PydanticRequestParamResolver(resolver) : resolver);
        }
        adapter.setArgumentResolvers(wrapped);
    }
}
