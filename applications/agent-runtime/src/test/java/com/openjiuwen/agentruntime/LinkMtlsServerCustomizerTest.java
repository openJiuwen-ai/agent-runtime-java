/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.IOException;
import java.nio.file.Path;
import java.security.KeyStoreException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.web.server.ConfigurableWebServerFactory;
import org.springframework.boot.web.server.Ssl;

import com.openjiuwen.runtime.foundation.security.LinkCertificateBundle;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;

/**
 * Tests of the server TLS wiring of agent_runtime/cli.py ({@code uvicorn_ssl_kwargs}).
 *
 * @since 2026-12-18
 */
class LinkMtlsServerCustomizerTest {
    @TempDir
    Path tmp;

    @Test
    void customize_modeOff_leavesFactoryUntouched() {
        // Given link mTLS off (the default)
        ConfigurableWebServerFactory factory = mock(ConfigurableWebServerFactory.class);
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(name -> null);
        // When
        new LinkMtlsServerCustomizer(config).customize(factory);
        // Then the listener stays plain HTTP
        verifyNoInteractions(factory);
    }

    @Test
    void customize_enforce_requiresClientCertificatesWithProfileMaterial() throws IOException, KeyStoreException {
        // Given an installed runtime identity and enforce mode
        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("gateway", "127.0.0.1:8775");
        endpoints.put("runtime", "127.0.0.1:8091");
        endpoints.put("agentserver", "127.0.0.1:8766");
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("test-deployment", endpoints, null, 1, null);
        Path profile = LinkCertificateBundle.materializeRole(bundle, "runtime", tmp.resolve("runtime"));
        Map<String, String> env = new HashMap<>();
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        env.put(LinkProfileModule.PROFILE_ENV, profile.toString());
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(env::get);
        ConfigurableWebServerFactory factory = mock(ConfigurableWebServerFactory.class);
        // When
        new LinkMtlsServerCustomizer(config).customize(factory);
        // Then
        ArgumentCaptor<Ssl> ssl = ArgumentCaptor.forClass(Ssl.class);
        ArgumentCaptor<SslBundles> bundles = ArgumentCaptor.forClass(SslBundles.class);
        verify(factory).setSsl(ssl.capture());
        verify(factory).setSslBundles(bundles.capture());
        assertThat(ssl.getValue().getClientAuth()).isEqualTo(Ssl.ClientAuth.NEED);
        assertThat(ssl.getValue().getBundle()).isEqualTo(LinkMtlsServerCustomizer.BUNDLE_NAME);
        SslBundle registered = bundles.getValue().getBundle(LinkMtlsServerCustomizer.BUNDLE_NAME);
        assertThat(registered.getStores().getKeyStore().size()).isEqualTo(1);
        assertThat(registered.getStores().getTrustStore().size()).isPositive();
        assertThat(registered.getOptions().getEnabledProtocols()).isNotEmpty()
            .allSatisfy(protocol -> assertThat(protocol).startsWith("TLSv1."));
    }
}
