/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.Map;

/**
 * Applies the resolved {@link ManagerWebSettings} to the embedded server and logging, the Java
 * equivalent of {@code uvicorn.run(app, host=..., port=..., log_level=...)} in manager_web.py.
 *
 * <p>Runs after the config data (application.yml, imported .env) has been loaded and before the
 * logging system is initialised. The values are added with the lowest precedence, so an explicit
 * {@code server.port}/{@code server.address}/{@code logging.level.root} still wins.
 *
 * @since 2026-12-18
 */
public class ManagerWebEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    /** Name of the property source added by this processor. */
    public static final String PROPERTY_SOURCE_NAME = "managerWebSettings";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        ManagerWebSettings settings = ManagerWebSettings.from(environment);
        Map<String, Object> values = new HashMap<>();
        values.put("server.port", Integer.toString(settings.port()));
        values.put("server.address", settings.host());
        values.put("logging.level.root", settings.springLogLevel());
        environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, values));
    }

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }
}
