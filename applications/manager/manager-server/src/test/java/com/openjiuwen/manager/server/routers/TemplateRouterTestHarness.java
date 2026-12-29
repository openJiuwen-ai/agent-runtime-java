/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;

import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * Test harness for the template routers: the Python {@code ManagerApiHarness} reduced to the HTTP layer.
 *
 * <p>Builds a standalone {@link MockMvc} around one controller with the application's Jackson conventions
 * (snake_case, unknown properties ignored) and the global error advice ({@link AppErrorModule}), so status codes
 * and {@code {"detail": ...}} bodies are rendered exactly as in the application. Authentication is a mocked
 * {@link AuthGuards}; the template services are Mockito mocks configured by each test.
 *
 * @since 2026-12-18
 */
final class TemplateRouterTestHarness {
    /** Bearer header accepted by {@link #adminGuards()}. */
    static final String ADMIN_TOKEN = "Bearer admin-token";

    /** Bearer header of an authenticated user who is not a platform admin. */
    static final String USER_TOKEN = "Bearer user-token";

    private TemplateRouterTestHarness() {
    }

    /**
     * The application object mapper conventions (see {@code App#managerJacksonCustomizer}).
     *
     * @return mapper
     */
    static ObjectMapper objectMapper() {
        return JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
            .build();
    }

    /**
     * Guards of the admin subtree: no token is 401, {@link #USER_TOKEN} is 403 {@code admin required},
     * {@link #ADMIN_TOKEN} passes.
     *
     * @return mocked guards
     */
    static AuthGuards adminGuards() {
        AuthGuards guards = mock(AuthGuards.class);
        CurrentUser admin = new CurrentUser("manager", "admin-1", false, List.of(), "Admin");
        CurrentUser user = new CurrentUser("manager", "user-1", false, List.of(), "User");
        when(guards.getCurrentUser(nullable(String.class))).thenAnswer(invocation -> {
            String header = invocation.getArgument(0);
            if (ADMIN_TOKEN.equals(header)) {
                return admin;
            }
            if (USER_TOKEN.equals(header)) {
                return user;
            }
            throw new HttpException(401, "unauthorized", Map.of("WWW-Authenticate", "Bearer"));
        });
        when(guards.requireManagerSurface(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(guards.requireAdmin(any())).thenAnswer(invocation -> {
            CurrentUser current = invocation.getArgument(0);
            if (!"admin-1".equals(current.userId())) {
                throw new HttpException(403, "admin required");
            }
            return current;
        });
        return guards;
    }

    /**
     * Standalone MockMvc for one controller with the global error advice.
     *
     * @param controller controller instance
     * @return MockMvc
     */
    static MockMvc mockMvc(Object controller) {
        return MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new AppErrorModule())
            .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper()))
            .build();
    }

    /**
     * A Mockito stand-in for a pydantic {@code *Out} record whose {@code template_id} is {@code templateId}
     * (the other components keep Mockito defaults). Serialised by Jackson through the record accessors.
     *
     * @param type record type
     * @param templateId template id returned by {@code templateId()}
     * @param <T> record type
     * @return the stub
     */
    static <T> T out(Class<T> type, String templateId) {
        T value = mock(type);
        try {
            Method accessor = type.getMethod("templateId");
            when(accessor.invoke(value)).thenReturn(templateId);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException exc) {
            throw new IllegalStateException("record has no templateId accessor: " + type, exc);
        }
        return value;
    }
}
