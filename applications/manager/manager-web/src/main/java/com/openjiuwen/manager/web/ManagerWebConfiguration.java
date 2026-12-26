/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Wiring of the Manager Web server (the {@code main()} part of manager_server/manager_web.py
 * that turns settings and CLI options into the app).
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class ManagerWebConfiguration {
    /**
     * Resolved settings.
     *
     * @param env Spring environment
     * @return settings
     */
    @Bean
    public ManagerWebSettings managerWebSettings(Environment env) {
        return ManagerWebSettings.from(env);
    }

    /**
     * Location of the built UI: an explicit {@code --dist}/{@code manager-web.dist} directory,
     * else the UI packaged into the jar by the {@code frontend} profile, else the default
     * {@link ManagerWeb#managerWebDist()} directory. A missing directory stops the startup with
     * {@code dist directory not found: <path>} like Python's {@code SystemExit}.
     *
     * @param settings resolved settings
     * @return the dist root
     */
    @Bean
    public DistRoot distRoot(ManagerWebSettings settings) {
        if (settings.dist().isPresent()) {
            return FileSystemDistRoot.open(settings.dist().get());
        }
        ClassLoader classLoader = ManagerWebConfiguration.class.getClassLoader();
        if (ClassPathDistRoot.isPresent(ClassPathDistRoot.DEFAULT_LOCATION, classLoader)) {
            return new ClassPathDistRoot(ClassPathDistRoot.DEFAULT_LOCATION, classLoader);
        }
        return FileSystemDistRoot.open(ManagerWeb.managerWebDist());
    }

    /**
     * Lets Tomcat pass {@code %2F} through undecoded, so {@code /idp} identifiers containing an
     * encoded slash reach Manager Server unchanged ({@code encoded_tail} relies on the raw path;
     * uvicorn accepts such paths while Tomcat rejects them by default).
     *
     * @return the connector customizer
     */
    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> encodedSolidusCustomizer() {
        return factory -> factory.addConnectorCustomizers(connector ->
                connector.setEncodedSolidusHandling(EncodedSolidusHandling.PASS_THROUGH.getValue()));
    }
}
