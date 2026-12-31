/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccessStub;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies the port of the Python {@code preferred_language}: the aliases, the preference chain and the
 * fallback to the configured language.
 */
class PreferredLanguageTest {
    @Test
    void theAliasesMapToChineseOrEnglish() {
        assertThat(PreferredLanguage.normalize("zh-CN")).isEqualTo("zh");
        assertThat(PreferredLanguage.normalize(" CN ")).isEqualTo("zh");
        assertThat(PreferredLanguage.normalize("en_US")).isEqualTo("en");
        assertThat(PreferredLanguage.normalize("fr")).isNull();
        assertThat(PreferredLanguage.normalize(null)).isNull();
    }

    @Test
    void theUserRowWinsThenTheDefaultRowThenTheConfiguredLanguage() {
        Map<String, String> rows = new HashMap<>();
        rows.put("user-1", "zh-CN");
        rows.put(PreferredLanguage.DEFAULT_USER_ID, "en-US");
        GatewayAccess gateway = new GatewayAccessStub(rows);

        assertThat(PreferredLanguage.resolve(true, gateway, "user-1", "en")).isEqualTo("zh-CN");
        assertThat(PreferredLanguage.resolve(true, gateway, "user-2", "en")).isEqualTo("en-US");
        rows.clear();
        assertThat(PreferredLanguage.resolve(true, gateway, "user-1", "zh")).isEqualTo("zh-CN");
        assertThat(PreferredLanguage.resolve(true, gateway, "user-1", null)).isEqualTo("en-US");
    }

    @Test
    void thePersonalEditionReadsOnlyTheConfiguredLanguage() {
        Map<String, String> rows = new HashMap<>();
        rows.put("user-1", "zh-CN");
        GatewayAccess gateway = new GatewayAccessStub(rows);

        assertThat(PreferredLanguage.resolve(false, gateway, "user-1", "en")).isEqualTo("en-US");
        assertThat(PreferredLanguage.resolve(false, gateway, "user-1", "zh-CN")).isEqualTo("zh-CN");
    }

    @Test
    void anExplicitTurnLanguageMapsToThePromptLanguage() {
        assertThat(PreferredLanguage.promptNameOf("zh")).isEqualTo("zh-CN");
        assertThat(PreferredLanguage.promptNameOf("en_US")).isEqualTo("en-US");
        assertThat(PreferredLanguage.promptNameOf("auto")).isNull();
    }

    @Test
    void theTurnLanguageIsDetectedFromTheInstruction() {
        assertThat(PreferredLanguage.detectPromptName("请帮我总结")).isEqualTo("zh-CN");
        assertThat(PreferredLanguage.detectPromptName("summarize this")).isNull();
        assertThat(PreferredLanguage.detectPromptName("")).isNull();
    }
}
