/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.instance.ClusterIdentity;
import com.openjiuwen.manager.server.core.instance.InstanceDataLifecycle;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.openjiuwen.manager.server.security.Keys;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_gateway_online_full_sync.py: when {@code maybe_full_sync_gateway_on_online}
 * triggers the full Gateway sync ({@code sync_data_to_gateway_on_register}).
 *
 * @since 2026-12-18
 */
class GatewayOnlineFullSyncTest {
    private final DbHandler handler = mock(DbHandler.class);

    private Endpoint endpoint;

    private InstanceDataLifecycle lifecycle;

    private InstanceServiceModule instanceService;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(bean);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @BeforeEach
    void setUp() {
        endpoint = mock(Endpoint.class);
        lifecycle = mock(InstanceDataLifecycle.class);
        instanceService = new InstanceServiceModule(
                provider(mock(LogMaskingRule.class)),
                provider(endpoint),
                provider(lifecycle),
                provider(mock(RuntimeConfigSync.class)),
                provider(mock(ClusterIdentity.class)),
                provider(mock(Keys.class)));
    }

    @Test
    void maybeFullSyncGatewayOnOnline_alreadyOnline_skipsSync() {
        // Given / When
        instanceService.maybeFullSyncGatewayOnOnline(handler, "jid-1", "online");

        // Then
        verify(lifecycle, never()).syncDataToGatewayOnRegister(any(), anyString());
    }

    @Test
    void maybeFullSyncGatewayOnOnline_pendingToOnline_syncsOnce() {
        // Given
        when(endpoint.requireGatewayEndpoint("jid-1")).thenReturn("http://gw:8080");
        when(lifecycle.syncDataToGatewayOnRegister(handler, "jid-1")).thenReturn(Map.of("ok", true));

        // When
        instanceService.maybeFullSyncGatewayOnOnline(handler, "jid-1", "pending");

        // Then
        verify(lifecycle).syncDataToGatewayOnRegister(handler, "jid-1");
    }

    @Test
    void maybeFullSyncGatewayOnOnline_offlineToOnline_syncsOnce() {
        // Given
        when(endpoint.requireGatewayEndpoint("jid-1")).thenReturn("http://gw:8080");
        when(lifecycle.syncDataToGatewayOnRegister(handler, "jid-1")).thenReturn(Map.of("ok", true));

        // When
        instanceService.maybeFullSyncGatewayOnOnline(handler, "jid-1", "offline");

        // Then
        verify(lifecycle).syncDataToGatewayOnRegister(handler, "jid-1");
    }

    @Test
    void maybeFullSyncGatewayOnOnline_noGatewayHost_skipsSync() {
        // Given
        when(endpoint.requireGatewayEndpoint("jid-1")).thenThrow(new IllegalArgumentException("no gateway_host"));

        // When
        instanceService.maybeFullSyncGatewayOnOnline(handler, "jid-1", "offline");

        // Then
        verify(lifecycle, never()).syncDataToGatewayOnRegister(any(), anyString());
    }
}
