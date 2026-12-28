/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tests the requests of the skill market against a server on the loopback interface.
 *
 * @since 2026-12-28
 */
class HubHttpTest {

    private final List<String> received = new CopyOnWriteArrayList<>();
    private final Map<String, String> environment = new ConcurrentHashMap<>();
    private final HubHttp hub = new HubHttp(HubAccess.of(environment::get), new ArtifactDownloads(),
            environment::get);
    private HttpServer server;
    private volatile int status = 200;
    private volatile String answer = "{\"code\":200,\"data\":{\"items\":[]}}";

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + exchange.getRequestHeaders().getFirst("X-System-Token") + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Location", "/elsewhere");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        environment.put("TEAM_SKILLS_HUB_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/");
        environment.put("TEAM_SKILLS_HUB_SYSTEM_TOKEN", "system");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private Map<String, Object> recommend() {
        return hub.recommend(Map.of("top_k", 1), hub.credentials("", ""));
    }

    private void assertFailure(String code, String message) {
        assertThatThrownBy(this::recommend).isInstanceOfSatisfying(HubFailure.class, failure -> {
            assertThat(failure.code()).isEqualTo(code);
            assertThat(failure).hasMessage(message);
        });
    }

    @Test
    void recommend_success_returnsData() {
        assertThat(recommend()).containsOnlyKeys("items");
        assertThat(received).containsExactly("POST /api/v1/recommend system {\"top_k\":1}");
    }

    @Test
    void recommend_unusableAnswer_isReportedWithoutItsText() {
        answer = "secret";
        assertFailure(HubFailure.MALFORMED, "Team Skills Hub API 响应不是合法 JSON");
        answer = "[]";
        assertFailure(HubFailure.MALFORMED, "Team Skills Hub API 响应格式错误");
        answer = "{\"code\":500,\"message\":\"secret\"}";
        assertFailure(HubFailure.REJECTED, "Team Skills Hub API 返回失败");
        answer = "{\"code\":200,\"data\":[]}";
        assertFailure(HubFailure.MALFORMED, "Team Skills Hub API 响应 data 格式错误");
        status = 503;
        assertFailure(HubFailure.REJECTED, "Team Skills Hub API 错误 HTTP 503");
    }

    @Test
    void recommend_redirect_isNotFollowedWithTheCredential() {
        status = 302;

        assertFailure(HubFailure.REJECTED, "Team Skills Hub API 错误 HTTP 302");
        assertThat(received).hasSize(1);
    }

    @Test
    void recommend_serverGone_isUnavailable() {
        server.stop(0);

        assertFailure(HubFailure.UNAVAILABLE, "无法连接 Team Skills Hub（ConnectException），请检查网络后重试");
    }

    @Test
    void recommend_plainHttpToAnotherHost_isRefused() {
        assertThatThrownBy(() -> hub.at("http://hub.example").recommend(Map.of(), Map.of()))
                .isInstanceOf(HubFailure.class);
        assertThatThrownBy(() -> hub.at("no address").recommend(Map.of(), Map.of())).isInstanceOf(HubFailure.class);
    }

    @Test
    void credentials_ofRequest_winOverThoseOfTheServer() {
        assertThat(hub.credentials("", "")).containsExactly(Map.entry("X-System-Token", "system"));
        assertThat(hub.credentials("own", "")).containsExactly(Map.entry("Authorization", "Bearer own"));
        assertThat(hub.credentials("own", "too")).isEmpty();
        environment.remove("TEAM_SKILLS_HUB_SYSTEM_TOKEN");
        environment.put("TEAM_SKILLS_HUB_USER_TOKEN", "user");
        assertThat(hub.credentials("", "")).containsExactly(Map.entry("Authorization", "Bearer user"));
    }

    @Test
    void credentials_ofTheServer_areNotSentToAnotherHub() {
        String configured = environment.get("TEAM_SKILLS_HUB_BASE_URL");

        assertThat(hub.at("https://hub.example").credentials("", "")).isEmpty();
        assertThat(hub.at("http://127.0.0.1:1").credentials("", "")).isEmpty();
        assertThat(hub.at("https://hub.example").credentials("own", "")).hasSize(1);
        assertThat(hub.at(configured).credentials("", "")).hasSize(1);
    }

    @Test
    void get_unknownResource_hasTheTextOfPython() {
        status = 404;

        assertThatThrownBy(() -> hub.get("/api/v1/plugins", Map.of("page", 1)))
                .isInstanceOfSatisfying(HubFailure.class, failure -> {
                    assertThat(failure.code()).isEqualTo(HubFailure.NOT_FOUND);
                    assertThat(failure).hasMessage("Team Skills Hub API 错误 HTTP 404");
                });
    }

    @Test
    void download_withoutUsableChecksum_isRefusedBeforeTheRequest() {
        for (String checksum : List.of("", "abc", "z".repeat(64))) {
            assertThatThrownBy(() -> hub.download(environment.get("TEAM_SKILLS_HUB_BASE_URL"), checksum, Path.of(".")))
                    .isInstanceOfSatisfying(HubFailure.class,
                            failure -> assertThat(failure.code()).isEqualTo(HubFailure.CHECKSUM_MISMATCH));
        }
        assertThat(received).isEmpty();
    }
}
