/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Tests for {@link ManagerWebSettings} and {@link ManagerWebCli}.
 *
 * @since 2026-12-18
 */
class ManagerWebSettingsTest {
    @Test
    void from_nothingConfigured_pythonDefaults() {
        // Given / When
        ManagerWebSettings settings = ManagerWebSettings.from(new MockEnvironment());

        // Then
        assertThat(settings.host()).isEqualTo("localhost");
        assertThat(settings.port()).isEqualTo(5273);
        assertThat(settings.proxyTarget()).isEqualTo("http://127.0.0.1:8765");
        assertThat(settings.logLevel()).isEqualTo("info");
        assertThat(settings.isWorkspaceQuotaEnabled()).isFalse();
        assertThat(settings.dist()).isEmpty();
        assertThat(settings.idpTarget()).isEmpty();
    }

    @Test
    void from_envAndCliValues_cliWinsAndEmptyEnvIgnored() {
        // Given
        MockEnvironment env = new MockEnvironment()
                .withProperty("MANAGER_WEB_PORT", "6000")
                .withProperty("manager-web.port", "7000")
                .withProperty("MANAGER_WEB_HOST", "")
                .withProperty("MANAGER_WEB_PROXY_TARGET", "http://manager:8765")
                .withProperty("WORKSPACE_QUOTA_ENABLED", "Yes");

        // When
        ManagerWebSettings settings = ManagerWebSettings.from(env);

        // Then
        assertThat(settings.port()).isEqualTo(7000);
        assertThat(settings.host()).isEqualTo("localhost");
        assertThat(settings.proxyTarget()).isEqualTo("http://manager:8765");
        assertThat(settings.isWorkspaceQuotaEnabled()).isTrue();
    }

    @Test
    void from_invalidValues_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> ManagerWebSettings.from(new MockEnvironment().withProperty("MANAGER_WEB_PORT", "x")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ManagerWebSettings.from(
                new MockEnvironment().withProperty("WORKSPACE_QUOTA_ENABLED", "maybe")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void springLogLevel_pythonNames_mapped() {
        // Given / When / Then
        assertThat(withLevel("warning").springLogLevel()).isEqualTo("WARN");
        assertThat(withLevel("CRITICAL").springLogLevel()).isEqualTo("ERROR");
        assertThat(withLevel("debug").springLogLevel()).isEqualTo("DEBUG");
    }

    private static ManagerWebSettings withLevel(String level) {
        return ManagerWebSettings.from(new MockEnvironment().withProperty("MANAGER_WEB_LOG_LEVEL", level));
    }

    @Test
    void toSpringArgs_pythonOptions_translated() {
        // Given
        String[] args = {"--host", "0.0.0.0", "--port=5300", "--dist", "/srv/dist", "--proxy-target",
            "http://m:8765", "--idp-target", "http://i:8770", "--server.shutdown=graceful"};

        // When / Then
        assertThat(ManagerWebCli.toSpringArgs(args)).containsExactly("--manager-web.host=0.0.0.0",
                "--manager-web.port=5300", "--manager-web.dist=/srv/dist", "--manager-web.proxy-target=http://m:8765",
                "--manager-web.idp-target=http://i:8770", "--server.shutdown=graceful");
        assertThat(ManagerWebCli.isHelpRequested(new String[] {"-h"})).isTrue();
        assertThatThrownBy(() -> ManagerWebCli.toSpringArgs(new String[] {"--port"}))
                .hasMessage("argument --port: expected one argument");
    }
}
