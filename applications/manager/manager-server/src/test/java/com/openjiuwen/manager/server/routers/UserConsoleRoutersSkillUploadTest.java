/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadConflictError;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadService;
import com.openjiuwen.manager.server.core.userconsole.UserConsoleService;
import com.openjiuwen.manager.server.core.userconsole.UserFaceUpstream;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;

import jakarta.validation.Validator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of the router cases of tests/unit_tests/manager/test_skill_upload.py
 * ({@code test_upload_request_status_filter_accepts_expired_only},
 * {@code test_upload_request_page_bounds_are_rejected}) plus the {@code SkillUploadError} to HTTP mapping of the
 * skill upload endpoints in user_console_routers.py.
 *
 * @since 2026-12-18
 */
class UserConsoleRoutersSkillUploadTest {
    private static final String BASE = "/api/v1/user-console/skills/upload-requests";

    private SkillUploadService skillUploads;

    private UserConsoleService userConsole;

    private MockMvc mvc;

    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        AuthGuards guards = mock(AuthGuards.class);
        CurrentUser user = new CurrentUser("user", "admin", false, List.of(), null);
        when(guards.getCurrentUser(nullable(String.class))).thenReturn(user);
        when(guards.requireUserSurface(any())).thenReturn(user);
        skillUploads = mock(SkillUploadService.class);
        userConsole = mock(UserConsoleService.class);
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        UserConsoleRouters controller = new UserConsoleRouters(guards, userConsole, mock(UserFaceUpstream.class),
                mock(ApprovalService.class), skillUploads, mock(AuthzService.class), new Settings(key -> null));
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        // The controller is @Validated: in the application Spring Boot's MethodValidationPostProcessor proxies it.
        ProxyFactory proxy = new ProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new MethodValidationInterceptor((Validator) validator));
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy())
                .setControllerAdvice(new AppErrorModule())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setValidator(validator)
                .build();
    }

    private MockHttpServletResponse perform(RequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return mapper.readTree(response.getContentAsByteArray());
    }

    @Test
    void listSkillUploadRequests_statusExpired_reachesService() throws Exception {
        // Given
        when(skillUploads.listMine("admin", null, "all", "expired", 1, 10))
                .thenReturn(Map.of("items", List.of(Map.of("order_num", "apr_x")), "total", 1));

        // When
        MockHttpServletResponse response = perform(get(BASE).param("scope", "all").param("status", "expired"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("data").get("items").get(0).get("order_num").asText()).isEqualTo("apr_x");
        assertThat(json(response).get("data").get("total").asInt()).isEqualTo(1);
    }

    @Test
    void listSkillUploadRequests_cancelledOrUnknownStatus_returns422() throws Exception {
        // Given / When / Then
        for (String invalid : List.of("cancelled", "bogus")) {
            assertThat(perform(get(BASE).param("status", invalid)).getStatus()).as(invalid).isEqualTo(422);
        }
        verifyNoInteractions(skillUploads);
    }

    @Test
    void listSkillUploadRequests_pageBoundsOutOfRange_returns422() throws Exception {
        // Given / When / Then
        for (String[] param : List.of(new String[] {"page", "0"}, new String[] {"page_size", "0"},
                new String[] {"page_size", "51"})) {
            MockHttpServletResponse response = perform(get(BASE).param("scope", "all").param(param[0], param[1]));
            assertThat(response.getStatus()).as(param[0] + "=" + param[1]).isEqualTo(422);
        }
        verifyNoInteractions(skillUploads);
    }

    @Test
    void findActiveSkillUploadRequest_noMatch_returnsNullData() throws Exception {
        // Given
        when(skillUploads.findActive("admin", "c1", "demo", "")).thenReturn(Optional.empty());

        // When
        MockHttpServletResponse response = perform(get(BASE + "/active").param("cluster_id", "c1")
                .param("skill_name", "demo"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("data").isNull()).isTrue();
    }

    @Test
    void recordInstallResult_serviceConflict_returnsStatusAndMessage() throws Exception {
        // Given
        when(skillUploads.recordInstallResult(any()))
                .thenThrow(new SkillUploadConflictError("digest does not match the request"));
        String body = "{\"cluster_id\":\"c1\",\"upload_id\":\"" + "a".repeat(32)
                + "\",\"digest\":\"sha256:x\",\"status\":\"installed\"}";

        // When
        MockHttpServletResponse response = perform(post(BASE + "/apr_x/install-result")
                .contentType(MediaType.APPLICATION_JSON).content(body));

        // Then
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).get("detail").asText()).isEqualTo("digest does not match the request");
    }

    @Test
    void submitSkillUploadRequest_contextNotAdmitted_returns403() throws Exception {
        // Given
        when(userConsole.userCanAccessContext(anyString(), anyString(), anyString(), anyString(), any(),
                isNull())).thenReturn(false);
        String body = "{\"cluster_id\":\"c1\",\"bot_id\":\"b1\",\"reason\":\"r\",\"approver_id\":\"u_admin\","
                + "\"package_info\":{}}";

        // When
        MockHttpServletResponse response = perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(body));

        // Then
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(403);
        assertThat(json(response).get("detail").asText()).isEqualTo("context not admitted");
        verify(userConsole).userCanAccessContext(eq("admin"), eq("c1"), eq(""), eq("b1"), any(), isNull());
        verifyNoInteractions(skillUploads);
    }

    @Test
    void submitSkillUploadRequest_explicitNullGroupIdOrReplace_returns422() throws Exception {
        // Given: pydantic `group_id: str = ""` and `replace: bool = False` reject an explicit null
        String prefix = "{\"cluster_id\":\"c1\",\"bot_id\":\"b1\",\"reason\":\"r\",\"approver_id\":\"u_admin\","
                + "\"package_info\":{},";

        // When
        MockHttpServletResponse nullGroup = perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content(prefix + "\"group_id\":null}"));
        MockHttpServletResponse nullReplace = perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content(prefix + "\"replace\":null}"));

        // Then
        assertThat(nullGroup.getStatus()).as(nullGroup.getContentAsString()).isEqualTo(422);
        assertThat(nullReplace.getStatus()).as(nullReplace.getContentAsString()).isEqualTo(422);
        verifyNoInteractions(userConsole, skillUploads);
    }
}
