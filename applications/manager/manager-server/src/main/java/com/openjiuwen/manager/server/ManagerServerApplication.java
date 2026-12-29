/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator;

/**
 * Spring Boot entry point. Java port of the Python application of the same name.
 *
 * <p>Python module classes keep their module names (rule 3 of the porting guide), so several packages contain
 * a class with the same simple name ({@code core.authz.Service}, {@code core.agentdefinition.Service}, ...).
 * Component bean names are therefore the fully qualified class names, which keeps them unique.
 *
 * @since 2026-12-18
 */
@SpringBootApplication(nameGenerator = FullyQualifiedAnnotationBeanNameGenerator.class)
public class ManagerServerApplication {
    /**
     * Starts the application.
     *
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(ManagerServerApplication.class, args);
    }
}
