/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Drives the unknown-path advice through the MVC exception chain.
 *
 * <p>An unmapped path is answered in production by the static resource handler, which raises
 * {@code NoResourceFoundException} after no controller was selected. The standalone MockMvc setup has no static
 * resource handler, so a catch-all controller stands in for it and raises the same exception. What is under
 * test is the advice: that it catches the exception for a path under the gateway prefix and lets the framework
 * handle a path anywhere else, as it did before the advice existed.
 */
class E2AHttpUnknownPathAdviceTest {
    private static final String PREFIX = "/api/v1";

    @Test
    void anUnmappedPathUnderThePrefixAnswersTheGatewayFailureShape() throws Exception {
        MvcResult result = mvc().perform(post(PREFIX + "/no/such/path").header("X-Request-Id", "req-404")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("\"request_id\":\"req-404\"").contains("\"ok\":false")
                .contains("\"code\":\"METHOD_NOT_FOUND\"").contains("path not found: /api/v1/no/such/path");
    }

    @Test
    void anUnmappedPathOutsideThePrefixIsLeftToTheFramework() throws Exception {
        MvcResult result = mvc().perform(get("/outside/no/such/path")).andReturn();

        // The advice rethrows, the framework's own resolver turns it into a plain 404, and no gateway body
        // is written: the answer of an application that shares this process is unchanged.
        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(result.getResponse().getContentAsString()).isEmpty();
    }

    @Test
    void thePrefixItselfIsUnderThePrefix() throws Exception {
        MvcResult result = mvc().perform(get(PREFIX)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(result.getResponse().getContentAsString()).contains("METHOD_NOT_FOUND");
    }

    @Test
    void aPathThatMerelyStartsWithThePrefixTextIsNotUnderIt() throws Exception {
        // "/api/v10/..." begins with the text of the prefix but is a different path.
        MvcResult result = mvc().perform(get("/api/v10/other")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(result.getResponse().getContentAsString()).isEmpty();
    }

    private static MockMvc mvc() {
        return standaloneSetup(new CatchAllRaisingResourceNotFound())
                .setControllerAdvice(new E2AHttpUnknownPathAdvice())
                .build();
    }

    /** Stands in for the static resource handler of a full MVC setup, which has no controller. */
    @RestController
    private static final class CatchAllRaisingResourceNotFound {
        /**
         * Raises the exception the way the static resource handler of a full MVC setup raises it.
         *
         * @param request the request no controller answers
         * @throws NoResourceFoundException always, as no resource matches
         */
        @RequestMapping("/**")
        public void raise(HttpServletRequest request) throws NoResourceFoundException {
            // Raised the way the static resource handler raises it: with the request path and no resource
            // path, so getResourcePath() is null and the advice has to read the request instead.
            throw new NoResourceFoundException(HttpMethod.valueOf(request.getMethod()), request.getRequestURI(), null);
        }
    }
}
