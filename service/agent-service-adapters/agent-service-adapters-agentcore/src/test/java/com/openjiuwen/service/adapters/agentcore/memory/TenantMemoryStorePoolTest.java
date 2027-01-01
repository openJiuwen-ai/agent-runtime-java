/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryApi;
import com.openjiuwen.service.adapters.common.memory.MemoryAddRequest;
import com.openjiuwen.service.adapters.common.memory.MemoryMessage;
import com.openjiuwen.service.adapters.common.memory.MemoryScope;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class TenantMemoryStorePoolTest {

    @Test
    void reusesTransportForTheSameTenantIdentityAndReplacesSessionPerRequest() {
        AtomicInteger apiCreations = new AtomicInteger();
        TenantMemoryStorePool pool = new TenantMemoryStorePool((configuration, apiKey) -> {
            apiCreations.incrementAndGet();
            return new Jiuwen2MemoryApi(configuration.getEndpoint(), configuration, apiKey);
        });
        MiddlewareProperties.Memory configuration = new MiddlewareProperties.Memory();
        configuration.setEndpoint("http://127.0.0.1:8137");

        TenantMemoryStorePool.TenantMemoryStore first = pool.get(
                TenantMemoryOptions.from("group", "bot", "user", "agent", "session-a"), configuration, "key");
        TenantMemoryStorePool.TenantMemoryStore second = pool.get(
                TenantMemoryOptions.from("group", "bot", "user", "agent", "session-b"), configuration, "key");

        assertThat(second.store()).isSameAs(first.store());
        assertThat(second.store().effectiveRequestScope(new MemoryScope("", "", "request-session", "")))
                .containsEntry("org", "group")
                .containsEntry("space", "bot")
                .containsEntry("user", "user")
                .containsEntry("agent", "agent")
                .containsEntry("session", "request-session");
        assertThat(apiCreations).hasValue(1);
        assertThat(pool.size()).isEqualTo(1);
    }

    @Test
    void isolatesDifferentTenantTriplesAndAgents() {
        TenantMemoryStorePool pool = new TenantMemoryStorePool((configuration, apiKey) ->
                new Jiuwen2MemoryApi(configuration.getEndpoint(), configuration, apiKey));
        MiddlewareProperties.Memory configuration = new MiddlewareProperties.Memory();

        pool.get(TenantMemoryOptions.from("group-a", "bot", "user", "agent", "session"), configuration, "key");
        pool.get(TenantMemoryOptions.from("group-b", "bot", "user", "agent", "session"), configuration, "key");
        pool.get(TenantMemoryOptions.from("group-a", "bot", "user", "agent-2", "session"), configuration, "key");

        assertThat(pool.size()).isEqualTo(3);
    }

    @Test
    void bindsCheckedIdentityHeadersToTheTenantTransport() throws IOException {
        AtomicReference<Headers> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.set(exchange.getRequestHeaders());
            byte[] response = "[{\"id\":\"unit-1\",\"segments\":[{\"content\":\"ok\"}]}]"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            MiddlewareProperties.Memory configuration = new MiddlewareProperties.Memory();
            configuration.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
            TenantMemoryStorePool pool = new TenantMemoryStorePool((settings, apiKey) ->
                    new Jiuwen2MemoryApi(settings.getEndpoint(), settings, apiKey));
            TenantMemoryStorePool.TenantMemoryStore store = pool.get(
                    TenantMemoryOptions.from("group", "bot", "user", "agent", "session"),
                    configuration,
                    "service-key");

            store.store().add(new MemoryAddRequest(
                    MemoryScope.empty(),
                    List.of(new MemoryMessage("user", "hello")),
                    Map.of()));

            assertThat(received.get().getFirst("X-Org-Id")).isEqualTo("group");
            assertThat(received.get().getFirst("X-Space-Id")).isEqualTo("bot");
            assertThat(received.get().getFirst("X-Principal-Type")).isEqualTo("user");
            assertThat(received.get().getFirst("X-Principal-Id")).isEqualTo("user");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void personalStoreDoesNotReceiveTenantIdentityHeaders() throws IOException {
        AtomicReference<Headers> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.set(exchange.getRequestHeaders());
            byte[] response = "[{\"id\":\"unit-1\",\"segments\":[{\"content\":\"ok\"}]}]"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            MiddlewareProperties.Memory configuration = new MiddlewareProperties.Memory();
            configuration.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
            Jiuwen2MemoryApi api = new Jiuwen2MemoryApi(
                    configuration.getEndpoint(), configuration, "personal-key");
            com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStore store =
                    new com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStore(
                            "personal-key", configuration, api);

            store.add(new MemoryAddRequest(
                    new MemoryScope("developer", "", "", ""),
                    List.of(new MemoryMessage("user", "hello")),
                    Map.of()));

            assertThat(received.get().getFirst("X-Org-Id")).isNull();
            assertThat(received.get().getFirst("X-Space-Id")).isNull();
            assertThat(received.get().getFirst("X-Principal-Id")).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retainsTheBoundedNumberOfTenantStoresAndEvictsTheLeastRecentlyUsedEntry() {
        TenantMemoryStorePool pool = new TenantMemoryStorePool(
                (configuration, apiKey) -> new Jiuwen2MemoryApi(configuration.getEndpoint(), configuration, apiKey),
                2, Duration.ofMinutes(10), Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC));
        MiddlewareProperties.Memory configuration = new MiddlewareProperties.Memory();

        pool.get(TenantMemoryOptions.from("org-a", "bot", "user", "agent", "session"), configuration, "key");
        pool.get(TenantMemoryOptions.from("org-b", "bot", "user", "agent", "session"), configuration, "key");
        pool.get(TenantMemoryOptions.from("org-c", "bot", "user", "agent", "session"), configuration, "key");

        assertThat(pool.size()).isEqualTo(2);
    }

    @Test
    void expiresTenantStoresAfterTheConfiguredIdleTime() {
        ManualClock time = new ManualClock(Instant.parse("2026-12-29T00:00:00Z"));
        TenantMemoryStorePool pool = new TenantMemoryStorePool(
                (configuration, apiKey) -> new Jiuwen2MemoryApi(configuration.getEndpoint(), configuration, apiKey),
                10, Duration.ofSeconds(30), time.asClock());
        MiddlewareProperties.Memory configuration = new MiddlewareProperties.Memory();

        pool.get(TenantMemoryOptions.from("org-a", "bot", "user", "agent", "session"), configuration, "key");
        time.elapse(Duration.ofSeconds(31));
        pool.get(TenantMemoryOptions.from("org-b", "bot", "user", "agent", "session"), configuration, "key");

        assertThat(pool.size()).isEqualTo(1);
    }

}
