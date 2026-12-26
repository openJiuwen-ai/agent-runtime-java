/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.userconsole.SharedViews;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.manager.server.schedulers.HeartbeatScanner;
import com.openjiuwen.manager.server.security.Keys;
import com.openjiuwen.manager.server.security.ManagerSigningKey;
import com.openjiuwen.manager.server.security.SignProvider;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.env.MockEnvironment;

/**
 * Tests of {@link App}: port of the manager_server/app.py factory and lifespan wiring.
 *
 * @since 2026-12-18
 */
class AppTest {
    private static final class Parts {
        private final Settings settings = Settings.of(Map.of());

        private final DevMode devMode = mock(DevMode.class);

        private final Db db = mock(Db.class);

        private final DbHandler handler = mock(DbHandler.class);

        private final TableInit tableInit = mock(TableInit.class);

        private final SharedViews sharedViews = mock(SharedViews.class);

        private final Keys keys = mock(Keys.class);

        private final SignProvider signProvider = mock(SignProvider.class);

        private final HeartbeatScanner scanner = mock(HeartbeatScanner.class);

        @SuppressWarnings("unchecked")
        private final ObjectProvider<LettuceConnectionFactory> redisFactory = mock(ObjectProvider.class);

        @SuppressWarnings("unchecked")
        private final ObjectProvider<StringRedisTemplate> redis = mock(ObjectProvider.class);

        App.Lifespan lifespan() {
            return new App.Lifespan(new App.LifespanParts(settings, devMode, db, handler, tableInit, sharedViews,
                keys, signProvider, scanner, redisFactory, redis));
        }
    }

    @Test
    void lifespanStart_noRedis_runsPythonStartupOrderWithLockFreeScan() {
        // Given: REDIS_URL unset (no Redis beans), a signing key in the key store
        Parts parts = new Parts();
        ManagerSigningKey key = new ManagerSigningKey("v1", new byte[32], new byte[32], "fp");
        when(parts.keys.getOrCreateManagerSigningKey(parts.handler)).thenReturn(key);
        when(parts.db.databaseConfigSummary()).thenReturn(Map.of("db_type", "sqlite"));
        App.Lifespan lifespan = parts.lifespan();

        // When
        lifespan.start();

        // Then: tables -> user access -> signing key -> heartbeat scan (Python lifespan order), lock-free branch
        InOrder order = inOrder(parts.tableInit, parts.sharedViews, parts.keys, parts.signProvider, parts.scanner);
        order.verify(parts.tableInit).initAllTables(parts.handler);
        order.verify(parts.sharedViews).initializeUserAccess(parts.handler);
        order.verify(parts.keys).getOrCreateManagerSigningKey(parts.handler);
        order.verify(parts.signProvider).setManagerSigningKey(key);
        order.verify(parts.scanner).start(any(DbHandler.class), isNull());
        assertThat(lifespan.isRunning()).isTrue();
        assertThat(lifespan.getPhase()).isEqualTo(App.LIFESPAN_PHASE);
    }

    @Test
    void lifespanStart_redisConfigured_startsFactoryAndPassesTemplate() {
        // Given: Redis beans exist (REDIS_URL set)
        Parts parts = new Parts();
        LettuceConnectionFactory factory = mock(LettuceConnectionFactory.class);
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(parts.redisFactory.getIfAvailable()).thenReturn(factory);
        when(parts.redis.getIfAvailable()).thenReturn(template);
        App.Lifespan lifespan = parts.lifespan();

        // When
        lifespan.start();
        lifespan.stop();

        // Then
        verify(factory).start();
        verify(parts.scanner).start(parts.handler, template);
        verify(parts.scanner).stop();
        assertThat(lifespan.isRunning()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(value = {
        "'',false",
        "none,false",
        "DISABLED,false",
        "redis://127.0.0.1:6379/0,true",
    })
    void redisConfigured_redisUrl_matchesShouldBootstrapRedis(String url, boolean expected) {
        // Given
        MockEnvironment env = new MockEnvironment().withProperty("REDIS_URL", url);
        ConditionContext context = mock(ConditionContext.class);
        when(context.getEnvironment()).thenReturn(env);

        // When / Then
        assertThat(new App.RedisConfigured().matches(context, null)).isEqualTo(expected);
    }

    @Test
    void managerJacksonCustomizer_records_snakeCaseIsoDatesAndIgnoreUnknown() throws Exception {
        // Given
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new App().managerJacksonCustomizer().customize(builder);
        ObjectMapper mapper = builder.build();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("cluster_id", "c1");
        payload.put("unknown_field", 1);

        // When
        String json = mapper.writeValueAsString(new Sample("c1", LocalDateTime.of(2026, 1, 2, 3, 4, 5)));
        Sample parsed = mapper.readValue(mapper.writeValueAsString(payload), Sample.class);

        // Then
        assertThat(json).isEqualTo("{\"cluster_id\":\"c1\",\"created_at\":\"2026-01-02T03:04:05\"}");
        assertThat(parsed.clusterId()).isEqualTo("c1");
    }

    /**
     * Wire-name sample.
     *
     * @param clusterId cluster id
     * @param createdAt creation time
     */
    record Sample(String clusterId, LocalDateTime createdAt) {
    }
}
