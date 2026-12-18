/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.manager.server.core.userconsole.SharedViews;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Logger;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.manager.server.schemas.PydanticLaxJson;
import com.openjiuwen.manager.server.schedulers.HeartbeatScanner;
import com.openjiuwen.manager.server.security.Keys;
import com.openjiuwen.manager.server.security.SignProvider;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.service.Bootstrap;
import com.openjiuwen.runtime.service.ServiceConfig;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.util.Locale;
import java.util.Set;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.jackson2.autoconfigure.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.boot.web.server.ConfigurableWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Port of manager_server/app.py.
 *
 * <p>Application factory ({@code create_app}) and lifespan:
 * <ul>
 * <li>JSON: the Jackson 2 {@code ObjectMapper} used by Spring MVC (selected with
 * {@code spring.http.converters.preferred-json-mapper=jackson2}) uses {@code SNAKE_CASE} names, ignores unknown
 * properties (pydantic {@code extra="ignore"}), writes ISO dates and reads scalars with the pydantic lax-mode rules
 * ({@link PydanticLaxJson});</li>
 * <li>CORS: any origin, credentials, any method and header (Starlette {@code CORSMiddleware} with
 * {@code allow_origins=["*"]} echoes the caller origin when credentials are allowed);</li>
 * <li>{@code redirect_slashes=False}: Spring MVC never redirects trailing slashes (no 307 leaking cluster DNS
 * through manager-web / Ingress);</li>
 * <li>bind address/port from {@code MANAGER_REST_HOST} / {@code MANAGER_REST_PORT};</li>
 * <li>the {@link DbHandler} bean (created from {@link Settings}, database initialised and connected) and the
 * optional Redis beans ({@link LettuceConnectionFactory}, {@link StringRedisTemplate}) that exist only when
 * {@code REDIS_URL} is set (Python {@code build_redis_client} returns {@code None} otherwise: lock-free
 * branch);</li>
 * <li>{@link Lifespan}: tables, user-plane access, Manager signing key and the heartbeat scan loop, in the
 * Python order.</li>
 * </ul>
 * Error handlers are registered by {@code AppErrorModule}; routes by the controllers and {@code Register}.
 *
 * @since 2026-12-18
 */
@Configuration
public class App implements WebMvcConfigurer {
    /** Lifecycle phase of {@link Lifespan}: before the default-phase background loops. */
    public static final int LIFESPAN_PHASE = Integer.MIN_VALUE + 1000;

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(App.class);

    private static final Set<String> DISABLED_REDIS_URLS = Set.of("none", "disabled");

    /**
     * Jackson 2 conventions of the manager API (Python field names on the wire), plus the pydantic v2 lax-mode
     * input rules of {@link PydanticLaxJson} (no number/boolean into {@code str}, pydantic {@code int}/{@code bool}
     * parsing) so request bodies are accepted and rejected like FastAPI does.
     *
     * @return builder customizer
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer managerJacksonCustomizer() {
        return builder -> builder
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
            .postConfigurer(PydanticLaxJson::configure);
    }

    /**
     * Wall clock shared by the services ({@code time.time()} / {@code datetime.now(timezone.utc)} in Python).
     * Tests replace it with a fixed clock.
     *
     * @return the UTC system clock
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Binds the embedded server to {@code MANAGER_REST_HOST:MANAGER_REST_PORT} (uvicorn {@code host}/{@code port}).
     *
     * @param settings manager settings
     * @return server customizer
     */
    @Bean
    public WebServerFactoryCustomizer<ConfigurableWebServerFactory> managerServerBinding(Settings settings) {
        return factory -> {
            factory.setPort(settings.port());
            try {
                factory.setAddress(InetAddress.getByName(settings.host()));
            } catch (UnknownHostException ex) {
                throw new IllegalStateException("invalid MANAGER_REST_HOST: " + settings.host(), ex);
            }
        };
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
            .allowedOriginPatterns("*")
            .allowedMethods("*")
            .allowedHeaders("*")
            .allowCredentials(true);
    }

    /**
     * Python {@code create_db_handler()} + {@code init_database()} + {@code connect()}; disconnected on shutdown.
     *
     * @param db database factory
     * @return connected handler
     */
    @Bean(destroyMethod = "disconnect")
    public DbHandler dbHandler(Db db) {
        DbHandler handler = db.createDbHandler();
        handler.initDatabase();
        handler.connect();
        return handler;
    }

    /**
     * Redis client used for the heartbeat-scan leader lock and other distributed locks (Python
     * {@code build_redis_client(settings)}); only present when {@code REDIS_URL} is configured.
     *
     * @param settings manager settings
     * @return unstarted connection factory (started by Spring)
     */
    @Bean
    @Conditional(RedisConfigured.class)
    public LettuceConnectionFactory redisConnectionFactory(Settings settings) {
        ServiceConfig config = Bootstrap.coerceConfig(settings.serviceConfigFields());
        return Bootstrap.buildRedisClient(config)
            .orElseThrow(() -> new IllegalStateException("REDIS_URL is set but no Redis client was built"));
    }

    /**
     * String template over {@link #redisConnectionFactory(Settings)}; only present when Redis is configured.
     * Inject it as {@code ObjectProvider<StringRedisTemplate>} or {@code Optional<StringRedisTemplate>}.
     *
     * @param redisConnectionFactory connection factory
     * @return template
     */
    @Bean
    @Conditional(RedisConfigured.class)
    public StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory redisConnectionFactory) {
        return new StringRedisTemplate(redisConnectionFactory);
    }

    /**
     * The lifespan bean.
     *
     * @param settings manager settings
     * @param devMode dev-mode probe
     * @param db database factory (summary)
     * @param handler database handler
     * @param tableInit table initialiser
     * @param sharedViews user-plane shared access initialiser
     * @param keys key store
     * @param signProvider signing key holder
     * @param heartbeatScanner heartbeat scan loop
     * @param redisFactory optional Redis connection factory
     * @param redis optional Redis template
     * @return lifecycle
     */
    @Bean
    public Lifespan lifespan(Settings settings, DevMode devMode, Db db, DbHandler handler, TableInit tableInit,
        SharedViews sharedViews, Keys keys, SignProvider signProvider, HeartbeatScanner heartbeatScanner,
        ObjectProvider<LettuceConnectionFactory> redisFactory, ObjectProvider<StringRedisTemplate> redis) {
        return new Lifespan(new LifespanParts(settings, devMode, db, handler, tableInit, sharedViews, keys,
            signProvider, heartbeatScanner, redisFactory, redis));
    }

    /**
     * Collaborators of {@link Lifespan}.
     *
     * @param settings manager settings
     * @param devMode dev-mode probe
     * @param db database factory
     * @param handler database handler
     * @param tableInit table initialiser
     * @param sharedViews user-plane shared access initialiser
     * @param keys key store
     * @param signProvider signing key holder
     * @param heartbeatScanner heartbeat scan loop
     * @param redisFactory optional Redis connection factory
     * @param redis optional Redis template
     */
    public record LifespanParts(Settings settings, DevMode devMode, Db db, DbHandler handler, TableInit tableInit,
        SharedViews sharedViews, Keys keys, SignProvider signProvider, HeartbeatScanner heartbeatScanner,
        ObjectProvider<LettuceConnectionFactory> redisFactory, ObjectProvider<StringRedisTemplate> redis) {
    }

    /**
     * Python {@code lifespan}: runs once all beans exist, before the default-phase background loops (approval
     * expirer, deployment executor) start.
     *
     * <p>Order: configure logging, offline-dev warning, create tables ({@code init_all_tables}), user-plane
     * shared access ({@code initialize_user_access}), Manager Ed25519 signing key (handshake public key and
     * delivery signing), Redis, heartbeat scan loop. Identity/account seeding moved to the standalone
     * authentication service; the management database no longer seeds users/organizations. The deployment
     * defaults snapshot sync and the deployment executor loop are started by the deployment service itself
     * when the application is ready.
     */
    public static final class Lifespan implements SmartLifecycle {
        private final LifespanParts parts;

        private volatile boolean running;

        /**
         * Creates the lifespan.
         *
         * @param parts collaborators
         */
        public Lifespan(LifespanParts parts) {
            this.parts = parts;
        }

        @Override
        public void start() {
            Logger.configureLogging();
            if (parts.devMode().offlineDevEnabled()) {
                LOG.warn("LOCAL OFFLINE DEVELOPMENT: cluster probes and config delivery are simulated; "
                    + "no runtime deployment.");
            }
            DbHandler handler = parts.handler();
            parts.tableInit().initAllTables(handler);
            parts.sharedViews().initializeUserAccess(handler);
            parts.signProvider().setManagerSigningKey(parts.keys().getOrCreateManagerSigningKey(handler));

            // Redis: distributed lock of the heartbeat-scan leader election.
            LettuceConnectionFactory factory = parts.redisFactory().getIfAvailable();
            if (factory != null && !factory.isRunning()) {
                factory.start();
            }
            StringRedisTemplate redis = parts.redis().getIfAvailable();
            parts.heartbeatScanner().start(handler, redis);
            running = true;
            LOG.info("startup version={} db={}", ManagerServer.VERSION, parts.db().databaseConfigSummary());
        }

        @Override
        public void stop() {
            parts.heartbeatScanner().stop();
            running = false;
            LOG.info("shutdown");
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return LIFESPAN_PHASE;
        }
    }

    /**
     * True when {@code REDIS_URL} is non-empty and not {@code none}/{@code disabled}
     * ({@code should_bootstrap_redis}).
     */
    static final class RedisConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String url = context.getEnvironment().getProperty("REDIS_URL", "");
            return !url.isEmpty() && !DISABLED_REDIS_URLS.contains(url.toLowerCase(Locale.ROOT));
        }
    }
}
