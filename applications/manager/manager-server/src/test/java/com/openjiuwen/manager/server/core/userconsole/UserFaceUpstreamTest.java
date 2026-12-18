/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

/**
 * Port of manager_server/tests/unit_tests/test_user_face_upstream.py.
 *
 * <p>The Python tests monkeypatch {@code _k8s_dns_context}, the settings, {@code get_instance_row} and
 * {@code UserConsoleService.user_can_access_instance}; here the DNS context hook is overridden and the
 * collaborators are Mockito mocks.
 *
 * @since 2026-12-18
 */
class UserFaceUpstreamTest {
    private static final Optional<UserFaceUpstream.K8sDnsContext> NO_CTX = Optional.empty();

    private static final Optional<UserFaceUpstream.K8sDnsContext> WX_CTX =
            Optional.of(new UserFaceUpstream.K8sDnsContext("wx", "svc.cluster.local"));

    private UserConsoleService userConsole;

    private InstanceServiceModule instances;

    private DbHandler handler;

    private final Map<String, String> env = new HashMap<>();

    @BeforeEach
    void setUp() {
        userConsole = mock(UserConsoleService.class);
        instances = mock(InstanceServiceModule.class);
        handler = mock(DbHandler.class);
        env.put("MANAGER_WEB_GATEWAY_HTTP_TARGET", "http://default-gw:19002");
        env.put("MANAGER_WEB_GATEWAY_WS_TARGET", "ws://default-gw:19000");
    }

    /** Resolver outside a cluster (no Kubernetes DNS context). */
    private UserFaceUpstream resolver() {
        return new UserFaceUpstream(handler, userConsole, instances, new Settings(env::get), new MockEnvironment()) {
            @Override
            protected Optional<K8sDnsContext> k8sDnsContext() {
                return Optional.empty();
            }
        };
    }

    private static Map<String, Object> row(Object gatewayHost) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", "jid-1");
        row.put("gateway_host", gatewayHost);
        return row;
    }

    @Test
    void coerceHttpUpstream_wsSchemes_mappedToHttp() {
        // Given / When / Then
        assertThat(UserFaceUpstream.coerceHttpUpstream("ws://gw:19000/", NO_CTX)).isEqualTo("http://gw:19000");
        assertThat(UserFaceUpstream.coerceHttpUpstream("wss://gw:19000", NO_CTX)).isEqualTo("https://gw:19000");
        assertThat(UserFaceUpstream.coerceHttpUpstream("https://web:5173/", NO_CTX)).isEqualTo("https://web:5173");
        assertThat(UserFaceUpstream.coerceHttpUpstream("gw:19000", NO_CTX)).isEqualTo("http://gw:19000");
        assertThat(UserFaceUpstream.coerceHttpUpstream("  ", NO_CTX)).isEmpty();
    }

    @Test
    void expandK8sHostname_shortAndSvcNs_expanded() {
        // Given / When / Then
        assertThat(UserFaceUpstream.expandK8sHostname("jiuwenclaw-web", "wx", "svc.cluster.local"))
                .isEqualTo("jiuwenclaw-web.wx.svc.cluster.local");
        assertThat(UserFaceUpstream.expandK8sHostname("jiuwenclaw-web.wx2", "wx", "svc.cluster.local"))
                .isEqualTo("jiuwenclaw-web.wx2.svc.cluster.local");
        assertThat(UserFaceUpstream.expandK8sHostname("jiuwenclaw-web.wx.svc.cluster.local", "wx",
                "svc.cluster.local")).isEqualTo("jiuwenclaw-web.wx.svc.cluster.local");
        assertThat(UserFaceUpstream.expandK8sHostname("example.com", "wx", "svc.cluster.local"))
                .isEqualTo("example.com");
    }

    @Test
    void expandK8sHostname_ipAndLocalhost_unchanged() {
        // Given / When / Then
        assertThat(UserFaceUpstream.expandK8sHostname("10.0.0.8", "wx", "svc.cluster.local")).isEqualTo("10.0.0.8");
        assertThat(UserFaceUpstream.expandK8sHostname("localhost.", "wx", "svc.cluster.local"))
                .isEqualTo("localhost");
        assertThat(UserFaceUpstream.expandK8sHostname("[::1]", "wx", "svc.cluster.local")).isEqualTo("[::1]");
    }

    @Test
    void coerceHttpUpstream_k8sContext_expandsHost() {
        // Given / When / Then
        assertThat(UserFaceUpstream.coerceHttpUpstream("http://jiuwenclaw-web:5173", WX_CTX))
                .isEqualTo("http://jiuwenclaw-web.wx.svc.cluster.local:5173");
        assertThat(UserFaceUpstream.coerceHttpUpstream("http://jiuwenclaw-web.wx2:5173/", WX_CTX))
                .isEqualTo("http://jiuwenclaw-web.wx2.svc.cluster.local:5173");
        assertThat(UserFaceUpstream.coerceHttpUpstream("https://gw.example.com/x", WX_CTX))
                .isEqualTo("https://gw.example.com/x");
    }

    @Test
    void resolveUserFaceUpstreams_noCookie_fallsBackToDefaults() {
        // Given / When
        UserFaceUpstreams result = resolver().resolveUserFaceUpstreams("u1", List.of(), null, false);

        // Then
        assertThat(result.gatewayHttp()).isEqualTo("http://default-gw:19002");
        assertThat(result.gatewayWs()).isEqualTo("http://default-gw:19000");
        verify(userConsole, never()).userCanAccessInstance(anyString(), anyString(), any());
    }

    @Test
    void resolveUserFaceUpstreams_admittedInstance_usesInstanceHost() {
        // Given
        when(userConsole.userCanAccessInstance(anyString(), anyString(), any())).thenReturn(true);
        when(instances.getInstanceRow(handler, "jid-1")).thenReturn(Optional.of(row("http://inst-gw:19000")));

        // When
        UserFaceUpstreams result = resolver().resolveUserFaceUpstreams("u1", List.of("g1"), "jid-1", false);

        // Then
        assertThat(result.gatewayHttp()).isEqualTo("http://inst-gw:19000");
        assertThat(result.gatewayWs()).isEqualTo("http://inst-gw:19000");
        assertThat(result.asHeaders()).containsExactly(
                Map.entry("X-Gateway-Http-Upstream", "http://inst-gw:19000"),
                Map.entry("X-Gateway-Ws-Upstream", "http://inst-gw:19000"));
    }

    @Test
    void resolveUserFaceUpstreams_unadmittedInstance_throwsPermissionError() {
        // Given
        when(userConsole.userCanAccessInstance(anyString(), anyString(), any())).thenReturn(false);

        // When / Then
        assertThatThrownBy(() -> resolver().resolveUserFaceUpstreams("u1", List.of(), "jid-denied", false))
                .isInstanceOf(SecurityException.class)
                .hasMessage("instance not admitted: jid-denied");
    }

    @Test
    void resolveUserFaceUpstreams_instanceWithoutGatewayAndNoDefault_throwsIncomplete() {
        // Given
        // The Python test monkeypatches the settings attribute to "" directly; an empty env var would fall back to
        // the default (env_ignore_empty=True), so the accessor is overridden instead.
        Settings emptyHttpTarget = new Settings(env::get) {
            @Override
            public String managerWebGatewayHttpTarget() {
                return "";
            }
        };
        UserFaceUpstream resolver = new UserFaceUpstream(handler, userConsole, instances, emptyHttpTarget,
                new MockEnvironment()) {
            @Override
            protected Optional<K8sDnsContext> k8sDnsContext() {
                return Optional.empty();
            }
        };
        when(userConsole.userCanAccessInstance(anyString(), anyString(), any())).thenReturn(true);
        when(instances.getInstanceRow(handler, "jid-1")).thenReturn(Optional.of(row(null)));

        // When / Then
        assertThatThrownBy(() -> resolver.resolveUserFaceUpstreams("u1", List.of("g1"), "jid-1", false))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("incomplete");
    }

    @Test
    void resolveUserFaceUpstreams_missingInstanceEvenWithBypass_failsClosed() {
        // Given
        when(instances.getInstanceRow(handler, "jid-gone")).thenReturn(Optional.empty());

        // When / Then
        assertThatThrownBy(() -> resolver().resolveUserFaceUpstreams("admin", List.of(), "jid-gone", true))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("instance not found: jid-gone");
        verify(userConsole, never()).userCanAccessInstance(anyString(), anyString(), any());
    }

    @Test
    void resolveUserFaceUpstreams_cachedUpstream_rechecksGrantAndCurrentGroups() {
        // Given
        when(userConsole.userCanAccessInstance(eq("u1"), eq("jid-1"), any())).thenReturn(true, true, false);
        when(instances.getInstanceRow(handler, "jid-1")).thenReturn(Optional.of(row("http://inst-gw:19000")));
        UserFaceUpstream resolver = resolver();

        // When
        for (List<String> groups : List.of(List.of("g1"), List.of("g2"))) {
            resolver.resolveUserFaceUpstreams("u1", groups, "jid-1", false);
        }

        // Then: the upstream lookup is cached, but the admission decision is NOT.
        verify(instances, times(1)).getInstanceRow(handler, "jid-1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<?>> groups = ArgumentCaptor.forClass(List.class);
        verify(userConsole, times(2)).userCanAccessInstance(eq("u1"), eq("jid-1"), groups.capture());
        assertThat(groups.getValue()).isEqualTo(List.of("g2"));
        assertThatThrownBy(() -> resolver.resolveUserFaceUpstreams("u1", List.of(), "jid-1", false))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("instance not admitted");
        verify(userConsole, times(3)).userCanAccessInstance(eq("u1"), eq("jid-1"), any());
    }
}
