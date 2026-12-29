/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Context smoke test: the application wires up with an external dist directory and applies the
 * Manager Web settings to the server.
 *
 * @since 2026-12-18
 */
@SpringBootTest
class ManagerWebApplicationTest {
    @TempDir
    static Path dist;

    @Autowired
    private DistRoot distRoot;

    @Autowired
    private Environment environment;

    @DynamicPropertySource
    static void distProperty(DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(dist.resolve("index.html"), "<html></html>", StandardCharsets.UTF_8);
        registry.add("manager-web.dist", dist::toString);
    }

    @Test
    void context_externalDist_wiredWithPythonDefaults() throws IOException {
        // Given the application context / When it starts
        // Then the configured dist directory is served and the Python defaults reach the server
        assertThat(distRoot).isInstanceOf(FileSystemDistRoot.class);
        assertThat(distRoot.describe()).isEqualTo(dist.toRealPath().toString());
        assertThat(environment.getProperty("server.port")).isEqualTo("5273");
        assertThat(environment.getProperty("server.address")).isEqualTo("localhost");
    }
}
