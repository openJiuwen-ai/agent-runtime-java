/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * FastAPI query binding through {@link PydanticQueryBindingConfig} in a full Spring MVC context: empty values are
 * validated instead of replaced by defaults, the last of repeated values wins, booleans follow pydantic.
 *
 * @since 2026-12-18
 */
class PydanticQueryBindingConfigTest {
    private AnnotationConfigWebApplicationContext context;

    private MockMvc mvc;

    /** Route under test. */
    @RestController
    static class Routes {
        @GetMapping("/list")
        Map<String, Object> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "force", defaultValue = "false") boolean force,
            @RequestParam(value = "search", defaultValue = "all") String search,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "enabled", required = false) Boolean enabled) {
            return Map.of("page", page, "force", force, "search", search, "scope", String.valueOf(scope),
                "enabled", String.valueOf(enabled));
        }
    }

    /** Web MVC context of the test. */
    @Configuration
    @EnableWebMvc
    @Import(PydanticQueryBindingConfig.class)
    static class WebConfig {
        @Bean
        Routes routes() {
            return new Routes();
        }

        @Bean
        AppErrorModule appErrorModule() {
            return new AppErrorModule();
        }
    }

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(WebConfig.class);
        context.refresh();
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void emptyValue_withDefault_validatedNotDefaulted() throws Exception {
        // Given / When / Then: FastAPI validates "" (int_parsing / bool_parsing), str keeps ""
        mvc.perform(get("/list").param("page", ""))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"int_parsing\", \"loc\": [\"query\", \"page\"],"
                + " \"msg\": \"Input should be a valid integer, unable to parse string as an integer\","
                + " \"input\": \"\"}]}", true));
        mvc.perform(get("/list").param("force", ""))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"bool_parsing\", \"loc\": [\"query\", \"force\"],"
                + " \"msg\": \"Input should be a valid boolean, unable to interpret input\", \"input\": \"\"}]}",
                true));
        mvc.perform(get("/list").param("enabled", ""))
            .andExpect(status().is(422))
            .andExpect(content().json(
                "{\"detail\": [{\"type\": \"bool_parsing\", \"loc\": [\"query\", \"enabled\"]}]}"));
        mvc.perform(get("/list").param("search", ""))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"search\": \"\", \"page\": 1, \"force\": false}"));
    }

    @Test
    void repeatedValue_singleValuedParam_lastWins() throws Exception {
        // Given / When / Then
        mvc.perform(get("/list").param("scope", "a", "b").param("page", "2", "3").param("enabled", "x", "y"))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"scope\": \"b\", \"page\": 3, \"enabled\": \"true\"}"));
    }

    @Test
    void booleanAndIntValues_pydanticRules_appliedThroughMvcConfig() throws Exception {
        // Given / When / Then
        mvc.perform(get("/list").param("force", "T").param("page", " 4 "))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"force\": true, \"page\": 4}"));
        mvc.perform(get("/list").param("force", "maybe"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"bool_parsing\", \"input\": \"maybe\"}]}"));
        mvc.perform(get("/list").param("page", "0x10"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"int_parsing\", \"input\": \"0x10\"}]}"));
    }
}
