/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** Verifies the envelope, the credentials and the addresses of the hub API. */
class HubAccessTest {
    private static final String PATH = "/api/v1/plugins";
    private static final String TOKEN = "user-token";

    private final Map<String, String> environment = new HashMap<>();
    private LoopbackServer server;
    private HubAccess hub;

    @BeforeEach
    void start() throws IOException {
        server = new LoopbackServer();
        environment.put("TEAM_SKILLS_HUB_BASE_URL", server.url("/"));
        environment.put("TEAM_SKILLS_HUB_USER_TOKEN", TOKEN);
        hub = HubAccess.of(environment::get);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void theDataOfTheEnvelopeIsReturnedAndTheQueryIsEncoded() {
        server.on(PATH, 200, "{\"code\":200,\"message\":\"ok\",\"data\":{\"total\":1}}");
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("search_keyword", "技能 a&b");
        query.put("category_id", null);
        query.put("desc", true);

        assertThat(hub.get(PATH, query)).isEqualTo(Map.of("total", 1));
        assertThat(server.requests()).singleElement().satisfies(request -> {
            assertThat(request.address()).isEqualTo(PATH + "?search_keyword=%E6%8A%80%E8%83%BD%20a%26b&desc=true");
            assertThat(request.headers().getFirst("Authorization")).isEqualTo("Bearer " + TOKEN);
        });
    }

    @Test
    void theSystemTokenWinsOverTheUserToken() {
        environment.put("TEAM_SKILLS_HUB_SYSTEM_TOKEN", "system-token");
        server.on(PATH, 200, "{\"data\":{}}");

        assertThat(hub.get(PATH, null)).isEmpty();
        assertThat(server.requests().get(0).headers().getFirst("X-System-Token")).isEqualTo("system-token");
        assertThat(server.requests().get(0).headers()).doesNotContainKey("Authorization");
    }

    @Test
    void theCredentialGoesToTheConfiguredHubOnly() {
        server.on(PATH, 200, "{\"data\":{}}");

        hub.withBaseUrl("http://localhost:" + server.port()).get(PATH, Map.of());
        hub.withBaseUrl(server.url("")).get(PATH, Map.of());
        hub.withBaseUrl(" ").get(PATH, Map.of());

        assertThat(server.requests()).extracting(request -> request.headers().getFirst("Authorization"))
                .containsExactly(null, "Bearer " + TOKEN, "Bearer " + TOKEN);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "404|{\"detail\":{\"message\":\"Asset not found\"}}|not_found|SkillHub 资源不存在",
        "500||rejected|Team Skills Hub API 错误 HTTP 500",
        "401|{\"message\":\"token user-token expired\"}|rejected|Team Skills Hub API 错误 HTTP 401: token *** expired",
        "302|{}|rejected|Team Skills Hub API 错误 HTTP 302",
        "200|{\"code\":500,\"message\":\"busy\"}|rejected|busy",
        "200|{\"code\":500}|rejected|Team Skills Hub API 返回失败",
        "200|{\"code\":\"x\",\"data\":{}}|malformed|Team Skills Hub API 响应 code 格式错误",
        "200|{\"code\":\"200\",\"data\":[]}|malformed|Team Skills Hub API 响应 data 格式错误",
        "200|[]|malformed|Team Skills Hub API 响应格式错误",
        "200|<html>|malformed|Team Skills Hub API 响应不是合法 JSON"})
    void aFailureHasTheTextOfPython(int status, String body, String code, String message) {
        server.on(PATH, status, body == null ? "" : body);

        HubFailure failure = failure(hub);

        assertThat(failure.code()).isEqualTo(code);
        assertThat(failure.status()).isEqualTo(status);
        assertThat(failure).hasMessage(message).hasNoCause();
    }

    @Test
    void aHubThatDoesNotAnswerIsUnavailable() {
        CountDownLatch release = new CountDownLatch(1);
        environment.put("TEAM_SKILLS_HUB_TIMEOUT", "0.3");
        server.on(PATH, exchange -> {
            try {
                release.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThat(failure(hub)).hasMessage("Hub 响应超时，请稍后重试");
        } finally {
            release.countDown();
        }
        server.close();
        HubFailure refused = failure(hub);
        assertThat(refused.code()).isEqualTo(HubFailure.UNAVAILABLE);
        assertThat(refused).hasMessage("无法连接 Team Skills Hub（ConnectException），请检查网络后重试");
    }

    @Test
    void theBaseAddressHasNoSlashAtTheEndAndADefault() {
        assertThat(hub.baseUrl()).isEqualTo(server.url(""));
        assertThat(hub.withBaseUrl(" https://other.example.com// ").baseUrl()).isEqualTo("https://other.example.com");
        assertThat(HubAccess.of(name -> null).baseUrl()).isEqualTo("https://swarmskills.openjiuwen.com");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://hub.example.com", "ftp://hub.example.com", "hub",
        "https://a:secret@hub.example.com", "https://hub.example.com/?q=secret", "https://hub example.com?q=secret"})
    void anUnusableBaseAddressFailsTheRequest(String address) {
        HubFailure failure = failure(hub.withBaseUrl(address));

        assertThat(failure).hasMessageNotContaining("secret").hasNoCause();
        assertThat(server.requests()).isEmpty();
    }

    @Test
    void theDownloadPolicyAllowsLoopbackOnlyForALocalHub() {
        ArtifactDownloads.Policy local = hub.downloadPolicy(10);
        assertThat(local.allowedHosts()).contains("127.0.0.1", "localhost", "*.obs.*.myhuaweicloud.com");
        assertThat(local.maxBytes()).isEqualTo(10);
        assertThat(local.timeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(local.isInsecureHttpAllowed()).isFalse();
        assertThat(local.isTlsVerified()).isTrue();

        assertThat(hub.withBaseUrl("https://hub.example.com").downloadPolicy(10).allowedHosts())
                .doesNotContain("127.0.0.1", "localhost");

        environment.put("TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS", " Files.example.com, .cdn.example.com ");
        environment.put("TEAM_SKILLS_HUB_ALLOW_INSECURE_HTTP", "Yes");
        environment.put("TEAM_SKILLS_HUB_TIMEOUT", "5");
        ArtifactDownloads.Policy configured = hub.downloadPolicy(10);
        assertThat(configured.allowedHosts()).containsExactly("files.example.com", ".cdn.example.com");
        assertThat(configured.isInsecureHttpAllowed()).isTrue();
        assertThat(configured.timeout()).isEqualTo(Duration.ofSeconds(30));
    }

    private static HubFailure failure(HubAccess hub) {
        return catchThrowableOfType(HubFailure.class, () -> hub.get(PATH, Map.of()));
    }
}
