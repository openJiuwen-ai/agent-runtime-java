/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.controller.session.SessionManageService;
import com.openjiuwen.service.spec.paths.AgentServicePaths;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

/**
 * Verifies the REST ingress switch: on by default, off when the embedder sets the property to false, and on
 * again when the property is set to true explicitly. The service beans behind the ingress must survive in
 * every case, because an embedder that disables the REST surface still depends on them.
 *
 * @since 2026-12-18
 */
class RestIngressSwitchTest {
    private static final String HEALTH = AgentServicePaths.HEALTH;

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class MinimalApplication {
    }

    @Nested
    @SpringBootTest(classes = MinimalApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @AutoConfigureTestRestTemplate
    class WhenPropertyIsAbsent {
        @Autowired
        private TestRestTemplate rest;

        @Autowired
        private ApplicationContext context;

        @Test
        void ingressIsOnByDefault() {
            ResponseEntity<String> response = rest.getForEntity(HEALTH, String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(context.getBean(SessionManageService.class)).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(classes = MinimalApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @TestPropertySource(properties = RestIngressSwitch.ENABLED_PROPERTY + "=false")
    @AutoConfigureTestRestTemplate
    class WhenPropertyIsFalse {
        @Autowired
        private TestRestTemplate rest;

        @Autowired
        private ApplicationContext context;

        @Test
        void ingressIsOffAndServiceBeansRemain() {
            ResponseEntity<String> response = rest.getForEntity(HEALTH, String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(context.getBean(SessionManageService.class)).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(classes = MinimalApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @TestPropertySource(properties = RestIngressSwitch.ENABLED_PROPERTY + "=true")
    @AutoConfigureTestRestTemplate
    class WhenPropertyIsTrue {
        @Autowired
        private TestRestTemplate rest;

        @Test
        void ingressIsOnWhenEnabledExplicitly() {
            ResponseEntity<String> response = rest.getForEntity(HEALTH, String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    @Nested
    @SpringBootTest(classes = MinimalApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            args = "--" + RestIngressSwitch.ENABLED_PROPERTY + "=true",
            properties = "spring.config.location=classpath:rest-ingress-override/application.yml")
    @AutoConfigureTestRestTemplate
    class WhenCommandLineOverridesEmbeddedConfig {
        @Autowired
        private TestRestTemplate rest;

        @Test
        void commandLineWinsOverApplicationConfig() {
            ResponseEntity<String> response = rest.getForEntity(HEALTH, String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }
}
