/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

/**
 * Shared fixtures of the deployment tests (SQLite temp file, mocked settings, deterministic env builder).
 *
 * @since 2026-12-18
 */
public final class DeploymentTestSupport {
    /** A path that never exists (no service-account namespace file). */
    public static final Path NO_FILE = Path.of("/nonexistent/namespace");

    private DeploymentTestSupport() {
    }

    /**
     * Opens a SQLite database in a temp file with the deployment tables (and any extra tables).
     *
     * @param dir temp directory
     * @param extra extra tables
     * @return connected handler
     */
    public static SQLiteHandler openSqlite(Path dir, TableDefinition... extra) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("deployment_ut.db").toString());
        handler.initDatabase();
        handler.connect();
        handler.initTable(DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF);
        handler.initTable(DeploymentModels.DEPLOYMENT_LOG_TABLE_DEF);
        handler.initTable(DeploymentModels.DEPLOYMENT_DEFAULT_ENV_TABLE_DEF);
        for (TableDefinition table : extra) {
            handler.initTable(table);
        }
        return handler;
    }

    /**
     * Settings mock with the Python defaults of the deploy section.
     *
     * @return settings mock (stubs can be overridden by the caller)
     */
    public static Settings settings() {
        Settings settings = mock(Settings.class);
        when(settings.deployEnabled()).thenReturn(true);
        when(settings.deployToolDir()).thenReturn("");
        when(settings.deployKubeconfig()).thenReturn("");
        when(settings.deployEnvSnapshot()).thenReturn("");
        when(settings.deployClusterType()).thenReturn("k8s");
        when(settings.deployToken()).thenReturn("");
        when(settings.deployMaxConcurrent()).thenReturn(2);
        when(settings.deployTaskTimeoutSeconds()).thenReturn(3600);
        when(settings.deployLogMaxLines()).thenReturn(4000);
        when(settings.deployLogMaxBytes()).thenReturn(524288);
        when(settings.deployHeartbeatStaleSeconds()).thenReturn(180);
        when(settings.namespace()).thenReturn("");
        return settings;
    }

    /**
     * Env builder with a fake process environment and no service-account namespace file.
     *
     * @param settings settings
     * @param processEnv fake process environment
     * @return env builder
     */
    public static EnvBuilder envBuilder(Settings settings, Map<String, String> processEnv) {
        return new EnvBuilder(settings, processEnv::get, NO_FILE);
    }

    /**
     * Toolkit mock that reports the tool tree as available (Python tests monkeypatch
     * {@code check_tool_available}) and seeds nothing from {@code .env.custom}.
     *
     * @return toolkit mock
     */
    public static Toolkit availableToolkit() {
        Toolkit toolkit = mock(Toolkit.class);
        when(toolkit.checkToolAvailable()).thenReturn(new Toolkit.ToolAvailability(true, ""));
        when(toolkit.readToolVersion()).thenReturn("test-version");
        when(toolkit.parseEnvCustom()).thenReturn(Map.of());
        when(toolkit.parseToolDefaults()).thenReturn(Map.of());
        return toolkit;
    }

    /**
     * Clock provider returning the given clock.
     *
     * @param clock clock
     * @return provider
     */
    @SuppressWarnings("unchecked")
    public static ObjectProvider<Clock> clockProvider(Clock clock) {
        ObjectProvider<Clock> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable(any())).thenReturn(clock);
        return provider;
    }

    /**
     * Deployment service over the given handler.
     *
     * @param handler DB handler
     * @param envBuilder env builder
     * @param toolkit toolkit
     * @return service
     */
    public static DeploymentService deploymentService(DbHandler handler, EnvBuilder envBuilder, Toolkit toolkit) {
        return new DeploymentService(handler, envBuilder, toolkit, clockProvider(Clock.systemUTC()));
    }
}
