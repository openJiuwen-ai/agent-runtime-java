/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of manager_server/tests/unit_tests/manager/test_app_errors.py plus the FastAPI default error bodies the
 * Python service relies on ({@code HTTPException}, unknown route, wrong method, request validation).
 *
 * @since 2026-12-18
 */
class AppErrorModuleTest {
    private MockMvc mvc;

    /**
     * Routes raising the errors under test.
     */
    @RestController
    static class BoomController {
        @GetMapping("/boom")
        Map<String, Object> boom() {
            throw new AppError(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, 409, Map.of("resource_id", "runtime-_01"));
        }

        @GetMapping("/http")
        Map<String, Object> http() {
            throw new HttpException(401, "unauthorized", Map.of("WWW-Authenticate", "Bearer"));
        }

        @GetMapping("/missing")
        Map<String, Object> missing() {
            throw new HttpException(404);
        }

        @GetMapping("/query")
        Map<String, Object> query(@RequestParam("page") int page) {
            return Map.of("page", page);
        }

        @PostMapping("/body")
        Map<String, Object> body(@RequestBody Map<String, Object> body) {
            return body;
        }
    }

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new BoomController())
            .setControllerAdvice(new AppErrorModule())
            .build();
    }

    @Test
    void resolveLocale_headers_xLanguageFirstThenAcceptLanguage() {
        // Given
        MockHttpServletRequest both = new MockHttpServletRequest();
        both.addHeader("X-Language", "en");
        both.addHeader("Accept-Language", "zh-CN");
        MockHttpServletRequest acceptOnly = new MockHttpServletRequest();
        acceptOnly.addHeader("Accept-Language", "zh-CN");

        // When / Then
        assertThat(AppErrorModule.normalizeLocale("zh-CN")).isEqualTo(Optional.of("zh"));
        assertThat(AppErrorModule.normalizeLocale("en-US,en;q=0.9")).isEqualTo(Optional.of("en"));
        assertThat(AppErrorModule.normalizeLocale("fr")).isEmpty();
        assertThat(AppErrorModule.normalizeLocale(" ZH_tw ")).isEqualTo(Optional.of("zh"));
        assertThat(AppErrorModule.resolveLocale(both)).isEqualTo("en");
        assertThat(AppErrorModule.resolveLocale(acceptOnly)).isEqualTo("zh");
        assertThat(AppErrorModule.resolveLocale(new MockHttpServletRequest())).isEqualTo("en");
        assertThat(AppErrorModule.resolveLocale(null, "zh")).isEqualTo("zh");
        assertThat(AppErrorModule.resolveLocale(acceptOnly, "fr")).isEqualTo("zh");
    }

    @Test
    void appErrorHandler_languageHeaders_localizedDetailWithParams() throws Exception {
        // Given / When / Then
        mvc.perform(get("/boom").header("Accept-Language", "zh-CN"))
            .andExpect(status().isConflict())
            .andExpect(content().json("{\"detail\": {\"code\": \"resource_id_already_exists\","
                + " \"message\": \"资源 ID 已存在：runtime-_01\", \"resource_id\": \"runtime-_01\"}}", true));
        mvc.perform(get("/boom").header("X-Language", "en"))
            .andExpect(status().isConflict())
            .andExpect(content().json("{\"detail\": {\"code\": \"resource_id_already_exists\","
                + " \"message\": \"Resource ID already exists: runtime-_01\", \"resource_id\": \"runtime-_01\"}}",
                true));
    }

    @Test
    void httpExceptionHandler_detailAndHeaders_rendered() throws Exception {
        // Given / When / Then
        mvc.perform(get("/http"))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string("WWW-Authenticate", "Bearer"))
            .andExpect(content().json("{\"detail\": \"unauthorized\"}", true));
        mvc.perform(get("/missing"))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\": \"Not Found\"}", true));
    }

    @Test
    void defaultHandlers_unknownRouteAndWrongMethod_fastApiBodies() throws Exception {
        // Given / When / Then
        mvc.perform(get("/nowhere"))
            .andExpect(status().isNotFound())
            .andExpect(content().json("{\"detail\": \"Not Found\"}", true));
        mvc.perform(post("/boom"))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(content().json("{\"detail\": \"Method Not Allowed\"}", true));
    }

    @Test
    void validationHandlers_missingQueryAndBadJson_return422() throws Exception {
        // Given / When / Then
        mvc.perform(get("/query"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"missing\", \"loc\": [\"query\", \"page\"],"
                + " \"msg\": \"Field required\", \"input\": null}]}", true));
        mvc.perform(get("/query").param("page", "x"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"int_parsing\", \"loc\": [\"query\", \"page\"],"
                + " \"msg\": \"Input should be a valid integer, unable to parse string as an integer\","
                + " \"input\": \"x\"}]}", true));
        mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{bad"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"json_invalid\"}]}"));
    }
}
