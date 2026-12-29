/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.managerconfigpush;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.template.A2aDiscovery;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.manager.server.security.ManagerLinkMTLSConfig;
import com.openjiuwen.manager.server.security.TlsLoopbackServer;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.security.LinkCertificateBundle;
import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Link mTLS enforce mode combined with the A2A DNS pin of {@code gateway_request}.
 *
 * <p>Python sends {@code _pinned_request(client, url, *network_target)} through the {@code httpx.AsyncClient} built
 * with the link target's {@code client_kwargs}, so in enforce mode the credential sync both dials the validated
 * address and authenticates the bound Gateway certificate. The Gateway stand-in is a loopback mTLS server holding the
 * bundle's gateway certificate; the fake resolver maps {@code gateway.internal} to a private address that the test
 * discovery then remaps to {@code 127.0.0.1} (the only thing changed is the dialled address).
 */
class ClientLinkMtlsPinTest {
    private static final String OUTBOUND_PATH = "/api/v1/a2a-outbound-templates";
    private static final String BINDING_TABLE = LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private final Map<String, String> env = new HashMap<>();
    private final List<String> resolved = new ArrayList<>();
    private TlsLoopbackServer gateway;
    private SQLiteHandler handler;
    private Client client;
    private String endpointUrl;

    /** Python monkeypatch of getaddrinfo plus loopback remapping of the validated address. */
    private final class PinDiscovery extends A2aDiscovery {
        @SuppressWarnings("unchecked")
        PinDiscovery() {
            super(null, null, mock(ObjectProvider.class));
        }

        @Override
        protected InetAddress[] resolve(String hostname, int port) throws UnknownHostException {
            resolved.add(hostname + ":" + port);
            return new InetAddress[] {InetAddress.getByName("gateway.internal".equals(hostname) ? "10.0.0.8"
                    : hostname)};
        }

        @Override
        public Map.Entry<String, String> validateTarget(String url, boolean allowHttp, boolean allowPrivateNetwork,
                boolean allowPublicHttp) {
            Map.Entry<String, String> target = super.validateTarget(url, allowHttp, allowPrivateNetwork,
                    allowPublicHttp);
            assertThat(target).isEqualTo(Map.entry("gateway.internal", "10.0.0.8"));
            return Map.entry(target.getKey(), "127.0.0.1");
        }
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        gateway = new TlsLoopbackServer();
        int port = gateway.port();
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("deployment-bootstrap-id",
                Map.of("gateway", "gateway.internal:" + port, "runtime", "runtime.internal:8091"), null);
        Path managerProfile = LinkCertificateBundle.materializeRole(bundle, "manager", tmp.resolve("manager"));
        LinkProfile gatewayProfile = LinkProfile.load(
                LinkCertificateBundle.materializeRole(bundle, "gateway", tmp.resolve("gateway")).toString());
        gateway.start(gatewayProfile.serverSslContext(), LinkProfile.serverSslParameters());
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        env.put(LinkProfileModule.PROFILE_ENV, managerProfile.toString());

        handler = new SQLiteHandler(tmp.resolve("manager_ut.db").toString());
        handler.initDatabase();
        handler.connect();
        handler.initTable(InstanceModels.INSTANCE_INFO_TABLE_DEF);
        handler.initTable(LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF);
        endpointUrl = "https://gateway.internal:" + port;
        OffsetDateTime now = OffsetDateTime.of(2026, 2, 3, 4, 5, 6, 0, ZoneOffset.UTC);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", "gateway-1");
        row.put("cluster_name", "gateway-1");
        row.put("gateway_host", endpointUrl);
        row.put("runtime_host", "https://runtime.internal:8091");
        row.put("created_by", "ut");
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName(), row);

        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.requireGatewayEndpoint(anyString())).thenAnswer(invocation -> endpointUrl);
        Db db = mock(Db.class);
        when(db.getDbHandler()).thenReturn(handler);
        A2aDiscovery pinDiscovery = new PinDiscovery();
        ObjectProvider<A2aDiscovery> discovery = mock(ObjectProvider.class);
        when(discovery.getObject()).thenReturn(pinDiscovery);
        client = new Client(mock(Settings.class), mock(DevMode.class), db, endpoint, discovery) {
            @Override
            protected ManagerLinkMTLSConfig linkMtlsConfig() {
                return ManagerLinkMTLSConfig.fromEnv(env::get);
            }
        };
    }

    @AfterEach
    void tearDown() throws IOException {
        client.close();
        gateway.close();
        handler.disconnect();
    }

    private static Map<String, Object> replacePayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("credential", Map.of("operation", "replace", "value", "secret"));
        payload.put("data", Map.of("network_policy", Map.of("allow_private_network", true)));
        return payload;
    }

    @Test
    void gatewayRequest_enforceWithNetworkTarget_pinsAddressAndAuthenticatesBoundGateway() {
        // Given link mTLS enforce mode and a credential replacement to a host resolving to a private address

        // When the credential sync is pushed
        Map<String, Object> result = client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH, replacePayload());

        // Then the validated address was dialled over mTLS; Host, SNI and host name checks keep the original name,
        // and the binding headers of the adopted profile are sent
        assertThat(result).containsEntry("success_flag", true).containsEntry("result", "ok");
        assertThat(resolved).containsExactly("gateway.internal:" + gateway.port());
        assertThat(gateway.serverNames()).containsExactly("gateway.internal");
        assertThat(gateway.requests()).singleElement().satisfies(head -> {
            assertThat(head).startsWith("POST " + OUTBOUND_PATH + " HTTP/1.1\r\n");
            assertThat(head).contains("Host: gateway.internal:" + gateway.port() + "\r\n");
            assertThat(head).contains("X-Jiuwenswarm-Mtls-Binding-Id: ").contains("X-Jiuwenswarm-Mtls-Binding-Epoch: ");
        });
    }

    @Test
    void gatewayRequest_enforceWithNetworkTarget_rejectsPeerOutsideBindingBeforeSending() {
        // Given an active binding whose gateway pin is not the served gateway certificate
        ManagerLinkMTLSConfig.fromEnv(env::get).bindingHeaders(handler, "gateway-1");
        handler.update(BINDING_TABLE, Map.of("cluster_id", "gateway-1"),
                Map.of("gateway_cert_fingerprint", "b".repeat(64)));

        // When / Then the push fails on the pin check and no request reaches the server
        assertThatThrownBy(() -> client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH, replacePayload()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("gateway HTTP push failed cluster_id='gateway-1' url=" + endpointUrl)
                .hasRootCauseInstanceOf(LinkProfileError.class)
                .hasMessageEndingWith("peer certificate is not authorized for this instance binding");
        assertThat(gateway.serverNames()).containsExactly("gateway.internal");
        assertThat(gateway.requests()).isEmpty();
    }
}
