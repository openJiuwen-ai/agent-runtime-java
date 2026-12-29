/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import org.springframework.boot.jackson2.autoconfigure.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * Port of openjiuwen_runtime/service/server/app.py (JSON conventions of the FastAPI app, as used by
 * agent_runtime).
 *
 * <p>Jackson 2 settings of the HTTP layer (selected with {@code spring.http.converters.preferred-json-mapper:
 * jackson2} in application.yml):
 * <ul>
 * <li>{@link PropertyNamingStrategies#SNAKE_CASE}: Java record components in camelCase serialize with the
 * Python snake_case wire names (explicit {@code @JsonProperty} wins);</li>
 * <li>unknown properties are ignored on input (pydantic models ignore extra keys by default);</li>
 * <li>{@code java.time} values are written as ISO-8601 strings (pydantic JSON mode), not timestamps;</li>
 * <li>{@code null} values are kept (pydantic {@code model_dump} keeps None unless a model opts out with
 * {@code @JsonInclude}).</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class AgentRuntimeJacksonConfig {
    /**
     * Customizes the auto-configured Jackson 2 {@code ObjectMapper}.
     *
     * @return the customizer
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer agentRuntimeJacksonCustomizer() {
        return builder -> builder
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .modulesToInstall(new JavaTimeModule())
            .featuresToDisable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }
}
