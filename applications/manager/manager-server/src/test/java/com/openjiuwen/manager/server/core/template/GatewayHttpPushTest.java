/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.server.managerconfigpush.Client;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_gateway_http_push.py: the {@code gateway_request} / {@code runtime_request}
 * / {@code http_request} entry points of {@code manager_config_push} and their parameters.
 *
 * <p>Python checks the re-exports of the package and the coroutine signatures; in Java the three entry points are
 * public methods of the {@link Client} bean (compiled with {@code -parameters}, so parameter names are visible).
 *
 * @since 2026-12-18
 */
class GatewayHttpPushTest {
    private static List<String> parameterNames(Method method) {
        return Arrays.stream(method.getParameters()).map(Parameter::getName).toList();
    }

    private static List<Method> publicMethods(String name) {
        return Arrays.stream(Client.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(name) && Modifier.isPublic(m.getModifiers()))
                .toList();
    }

    @Test
    void gatewayRequest_signature_takesClusterMethodPathBusinessOnly() throws NoSuchMethodException {
        // Given / When
        Method gateway = Client.class.getMethod("gatewayRequest", String.class, String.class, String.class,
                Map.class);

        // Then: business fields only, no revision / encryption knobs; result is the response envelope
        assertThat(parameterNames(gateway)).containsExactly("clusterId", "method", "path", "business");
        assertThat(gateway.getReturnType()).isEqualTo(Map.class);
        for (Method overload : publicMethods("gatewayRequest")) {
            assertThat(parameterNames(overload)).doesNotContain("revision", "encSection", "encWrap");
        }
    }

    @Test
    void runtimeRequest_signature_exists() throws NoSuchMethodException {
        // Given / When
        Method runtime = Client.class.getMethod("runtimeRequest", String.class, String.class, String.class,
                Map.class);

        // Then
        assertThat(parameterNames(runtime)).containsExactly("clusterId", "method", "path", "payload");
    }

    @Test
    void httpRequest_endpoint_isPassedExplicitly() throws NoSuchMethodException {
        // Given / When: Python declares endpoint keyword-only; Java has an explicit endpoint argument and an
        // options record carrying it
        Method simple = Client.class.getMethod("httpRequest", String.class, String.class, String.class,
                String.class, Map.class, String.class);
        Method full = Client.class.getMethod("httpRequest", String.class, String.class, String.class,
                String.class, Map.class, Client.PushOptions.class);

        // Then
        assertThat(parameterNames(simple)).containsExactly("clusterId", "role", "method", "path", "jsonBody",
                "endpoint");
        assertThat(Arrays.stream(Client.PushOptions.class.getRecordComponents()).map(c -> c.getName()).toList())
                .contains("endpoint", "timeout", "handler", "networkTarget");
        assertThat(full.getReturnType()).isEqualTo(Client.Response.class);
    }
}
