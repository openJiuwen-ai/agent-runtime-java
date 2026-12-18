/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.time.Clock;
import java.util.Optional;

import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.openjiuwen.manager.identity.core.DirectoryAuthorizationClient;
import com.openjiuwen.manager.identity.core.auth.Service;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService;
import com.openjiuwen.manager.identity.infrastructure.Db;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.manager.identity.security.JwtKeys;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

/**
 * Port of identity_center/app.py (FastAPI application factory {@code create_app} and its {@code lifespan}).
 *
 * <p>The lifespan becomes a {@link SmartLifecycle} that runs before the embedded web server accepts requests:
 * configure logging, prepare and connect the database, create all tables, create the identity federation service
 * (requires a SQLAlchemy handler), seed the default organisation and users, bootstrap the JWT signing key (generated
 * once as RSA-2048 and stored in the identity database, so every replica reads the same row and Kubernetes
 * replicas stay consistent without Secret syncing) and create the directory authorization client (constructing it
 * performs no authorization-service request). Shutdown closes the client, the federation service and the
 * database, in that order. The objects Python keeps on {@code app.state} are exposed by {@link #federationService()}
 * and {@link #directoryAuthorizer()}; the federation service is also registered as the singleton bean
 * {@value #FEDERATION_SERVICE_BEAN} once created, so routers can look it up with an
 * {@code ObjectProvider<IdentityFederationService>} (empty until startup finished, then a 503 in Python terms).
 *
 * <p>CORS: every origin, method and header, with credentials (Starlette {@code CORSMiddleware} with
 * {@code allow_origins=["*"]}), implemented by the servlet filter {@link CorsMiddleware} so preflights of every
 * path are answered exactly like Starlette. Routers are Spring controllers carrying the full paths listed in
 * {@code routers.Register}; {@link RouteTable} runs before every other interceptor and restores the FastAPI
 * router answers for {@code HEAD} and plain {@code OPTIONS} requests (405).
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class App implements SmartLifecycle, WebMvcConfigurer {
    /** OpenAPI title. */
    public static final String TITLE = "identity-center";

    /** OpenAPI description. */
    public static final String DESCRIPTION =
            "JiuwenClaw identity/authentication service (OAuth2 + JWT, standalone identity database)";

    /** Bean name of the federation service registered at startup ({@code app.state.federation_service}). */
    public static final String FEDERATION_SERVICE_BEAN = "federationService";

    /** Runs before the web server (phase {@code DEFAULT_PHASE - 2048}) starts and after it stops. */
    private static final int PHASE = 0;

    private static final Logger LOG =
            com.openjiuwen.manager.identity.infrastructure.Logger.getLogger(App.class.getName());

    private final Settings settings;
    private final Db db;
    private final DbHandler dbHandler;
    private final TableInit tableInit;
    private final Service authService;
    private final JwtKeys jwtKeys;
    private final Clock clock;
    private final ConfigurableListableBeanFactory beanFactory;
    private final RouteTable routeTable;

    private volatile boolean running;
    private volatile IdentityFederationService federationService;
    private volatile DirectoryAuthorizationClient directoryAuthorizer;

    /**
     * Creates the application.
     *
     * @param settings identity settings
     * @param db database configuration
     * @param dbHandler identity database handler bean
     * @param tableInit table creation
     * @param authService auth module functions ({@code seed_defaults})
     * @param jwtKeys JWT signing key store
     * @param clockProvider clock (system UTC clock when no bean is defined)
     * @param beanFactory bean factory the federation service is registered in
     * @param routeTable FastAPI router parity interceptor
     */
    public App(Settings settings, Db db, DbHandler dbHandler, TableInit tableInit, Service authService,
            JwtKeys jwtKeys, ObjectProvider<Clock> clockProvider, ConfigurableListableBeanFactory beanFactory,
            RouteTable routeTable) {
        this.settings = settings;
        this.db = db;
        this.dbHandler = dbHandler;
        this.tableInit = tableInit;
        this.authService = authService;
        this.jwtKeys = jwtKeys;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
        this.beanFactory = beanFactory;
        this.routeTable = routeTable;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // The router decides 405 before any dependency (such as require_admin) runs.
        registry.addInterceptor(routeTable).order(Ordered.HIGHEST_PRECEDENCE);
    }

    /**
     * Lifespan startup.
     */
    @Override
    public void start() {
        com.openjiuwen.manager.identity.infrastructure.Logger.configureLogging();
        dbHandler.initDatabase();
        dbHandler.connect();
        tableInit.initAllTables(dbHandler);

        if (!(dbHandler instanceof SQLAlchemyHandler)) {
            throw new IllegalStateException("identity federation requires a SQLAlchemy database handler");
        }
        federationService = IdentityFederationService.create((SQLAlchemyHandler) dbHandler, settings, clock);
        if (!beanFactory.containsSingleton(FEDERATION_SERVICE_BEAN)) {
            beanFactory.registerSingleton(FEDERATION_SERVICE_BEAN, federationService);
        }

        authService.seedDefaults(dbHandler);

        // JWT signing key: bootstrapped in the database (generated as RSA-2048 when missing) and cached in-process.
        jwtKeys.loadSigningKey(dbHandler);

        LOG.info("startup version={} db={} issuer={} audience={} access_ttl={}", IdentityCenter.VERSION,
                db.databaseConfigSummary(), settings.jwtIssuer(), settings.jwtAudience(),
                settings.accessTtlSeconds());
        // Constructing the client performs no authorization-service request.
        directoryAuthorizer = new DirectoryAuthorizationClient(settings.managerBaseUrl());
        running = true;
    }

    /**
     * Lifespan shutdown.
     */
    @Override
    public void stop() {
        running = false;
        try {
            DirectoryAuthorizationClient authorizer = directoryAuthorizer;
            if (authorizer != null) {
                authorizer.close();
            }
        } finally {
            try {
                IdentityFederationService federation = federationService;
                if (federation != null) {
                    federation.close();
                }
            } finally {
                dbHandler.disconnect();
                LOG.info("shutdown");
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /**
     * {@code app.state.federation_service}: empty before startup finished or after shutdown began.
     *
     * @return federation service
     */
    public Optional<IdentityFederationService> federationService() {
        return Optional.ofNullable(federationService);
    }

    /**
     * {@code app.state.directory_authorizer}.
     *
     * @return directory authorization client
     * @throws IllegalStateException before startup finished
     */
    public DirectoryAuthorizationClient directoryAuthorizer() {
        DirectoryAuthorizationClient authorizer = directoryAuthorizer;
        if (authorizer == null) {
            throw new IllegalStateException("directory authorizer is not initialized");
        }
        return authorizer;
    }

    /**
     * {@code app.state.db_handler}.
     *
     * @return identity database handler
     */
    public DbHandler dbHandler() {
        return dbHandler;
    }
}
