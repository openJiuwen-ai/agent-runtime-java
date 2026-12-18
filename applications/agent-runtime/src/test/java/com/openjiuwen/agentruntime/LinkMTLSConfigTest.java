/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.MTLSDeploymentIdentity;

/**
 * Port of the configuration tests of agent_runtime/tests/test_link_mtls.py and the non-enforce case of
 * tests/test_link_profile_runtime.py (the real-TLS middleware case needs a live HTTPS server and is covered by
 * {@code LinkMtlsServerCustomizerTest}).
 *
 * @since 2026-12-18
 */
class LinkMTLSConfigTest {
    @TempDir
    Path tmp;

    private final Map<String, String> env = new HashMap<>();

    private static LinkMTLSConfig enforced(MTLSDeploymentIdentity identity, String secret) {
        return new LinkMTLSConfig(LinkMTLSMode.ENFORCE, null, null, null, null, identity, secret,
            LinkMtls.DEFAULT_HEADLESS_SERVICE, LinkMtls.DEFAULT_CLUSTER_DOMAIN, LinkMtls.DEFAULT_MOUNT_DIR);
    }

    @Test
    void fromEnv_defaultOff_keepsPlainHttp() {
        // Given no link variables
        // When
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(env::get);
        // Then
        assertThat(config.mode()).isEqualTo(LinkMTLSMode.OFF);
        assertThat(config.uvicornSslKwargs()).isEmpty();
        assertThat(config.agentserverUrl("pod-1", "ns-a", 8080, "/sse", "10.0.0.8"))
            .isEqualTo("http://10.0.0.8:8080/sse");
        assertThat(config.agentserverEnv()).isEmpty();
        assertThat(config.routeMetadata()).isEmpty();
        assertThat(config.headlessService()).isEqualTo("jiuwenswarm-agentserver");
        assertThat(config.clusterDomain()).isEqualTo("cluster.local");
        assertThat(config.mountDir()).isEqualTo("/etc/jiuwenswarm/link-mtls");
    }

    @Test
    void fromEnv_enforceWithExternalCertificatePaths_requiresPinnedProfile() throws IOException {
        // Given enforce and external certificate files but no installed profile
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        for (String name : List.of("JIUWENSWARM_LINK_MTLS_CA_FILE", "JIUWENSWARM_LINK_MTLS_CERT_FILE",
            "JIUWENSWARM_LINK_MTLS_KEY_FILE")) {
            Path path = tmp.resolve(name);
            Files.writeString(path, "placeholder", StandardCharsets.UTF_8);
            env.put(name, path.toString());
        }
        env.put("JIUWENSWARM_LINK_MTLS_PROFILE", tmp.resolve("runtime/profile.json").toString());
        // When / Then
        assertThatThrownBy(() -> LinkMTLSConfig.fromEnv(env::get))
            .isInstanceOf(LinkProfileError.class)
            .hasMessageContaining("not installed");
    }

    @Test
    void fromEnv_invalidMode_raises() {
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "strict");
        assertThatThrownBy(() -> LinkMTLSConfig.fromEnv(env::get))
            .isInstanceOf(LinkProfileError.class)
            .hasMessage("JIUWENSWARM_LINK_MTLS_MODE must be off, observe or enforce");
    }

    @Test
    void fromEnv_sharedOverrides_strippedAndApplied() {
        env.put("AGENT_RUNTIME_LINK_MTLS_AGENTSERVER_SECRET", " tls-secret ");
        env.put("AGENT_RUNTIME_LINK_MTLS_HEADLESS_SERVICE", "svc");
        env.put("AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN", " ");
        env.put("AGENT_RUNTIME_LINK_MTLS_MOUNT_DIR", "/mnt/tls/");
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(env::get);
        assertThat(config.agentserverSecret()).isEqualTo("tls-secret");
        assertThat(config.headlessService()).isEqualTo("svc");
        assertThat(config.clusterDomain()).isEqualTo("cluster.local");
        assertThat(config.mountDir()).isEqualTo("/mnt/tls/");
    }

    @Test
    void enforce_bindingMetadata_andHttpsDns() {
        // Given an enforced config with a pinned identity
        LinkMTLSConfig config = enforced(new MTLSDeploymentIdentity("deployment-1", "binding-1", 3), "tls-secret");
        // When / Then
        assertThat(config.routeMetadata()).containsExactly(Map.entry("mtls_deployment_id", "deployment-1"),
            Map.entry("mtls_binding_id", "binding-1"), Map.entry("mtls_binding_epoch", 3));
        assertThat(config.agentserverUrl("agentserver-abc", "tenant-a", 8080, "/sse", "10.0.0.8"))
            .isEqualTo("https://agentserver-abc.jiuwenswarm-agentserver.tenant-a.svc.cluster.local:8080/sse");
    }

    @Test
    void enforce_agentserverEnv_mountPaths() {
        LinkMTLSConfig config = new LinkMTLSConfig(LinkMTLSMode.ENFORCE, null, null, null, null,
            new MTLSDeploymentIdentity("d", "b", 1), "", "svc", "cluster.local", "/mnt/tls//");
        assertThat(config.agentserverEnv()).containsExactly(
            Map.entry("JIUWENSWARM_LINK_MTLS_PROFILE", "/mnt/tls/profile.json"),
            Map.entry("JIUWENSWARM_LINK_MTLS_MODE", "enforce"),
            Map.entry("JIUWENSWARM_LINK_MTLS_CA_FILE", "/mnt/tls/ca.crt"),
            Map.entry("JIUWENSWARM_LINK_MTLS_CERT_FILE", "/mnt/tls/tls.crt"),
            Map.entry("JIUWENSWARM_LINK_MTLS_KEY_FILE", "/mnt/tls/tls.key"));
    }

    @Test
    void enforce_withoutProfile_clientAndServerKwargsRaise() {
        LinkMTLSConfig config = enforced(null, "");
        assertThatThrownBy(() -> config.clientKwargs("agentserver"))
            .isInstanceOf(LinkProfileError.class).hasMessage("enforce requires a pinned deployment profile");
        assertThatThrownBy(config::uvicornSslKwargs)
            .isInstanceOf(LinkProfileError.class).hasMessage("enforce requires a pinned deployment profile");
        assertThatThrownBy(() -> config.validateIncoming(Map.of()))
            .isInstanceOf(LinkProfileError.class).hasMessageContaining("header-only validation is unsafe");
        assertThatThrownBy(() -> config.requireSecureUrl("http://x", "agentserver URL"))
            .isInstanceOf(LinkProfileError.class)
            .hasMessage("agentserver URL must use https:// when JIUWENSWARM_LINK_MTLS_MODE=enforce: 'http://x'");
        assertThatCode(() -> config.requireSecureUrl("HTTPS://x", "u")).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "observe"})
    void fromEnv_incompleteExistingIdentity_doesNotBreakNonEnforce(String mode) {
        // Given a profile path that is not installed
        env.put("JIUWENSWARM_LINK_MTLS_MODE", mode);
        env.put("JIUWENSWARM_LINK_MTLS_PROFILE", "/not-installed/profile.json");
        // When
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(env::get);
        // Then
        assertThat(config.clientKwargs("agentserver")).isEmpty();
        assertThat(config.uvicornSslKwargs()).isEmpty();
        assertThat(config.bindingHeaders()).isEmpty();
    }

    @Test
    void certFingerprint_pemCertificate_sha256OfDer() throws IOException {
        // Given a PEM wrapping the bytes "abc"
        Path cert = tmp.resolve("tls.crt");
        Files.writeString(cert, "-----BEGIN CERTIFICATE-----\nYWJj\n-----END CERTIFICATE-----\n",
            StandardCharsets.UTF_8);
        LinkMTLSConfig config = new LinkMTLSConfig(LinkMTLSMode.ENFORCE, null, null, cert.toString(), null, null,
            "", "s", "c", "m");
        // When / Then sha256("abc")
        assertThat(config.certFingerprint())
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(new LinkMTLSConfig(LinkMTLSMode.OFF).certFingerprint()).isEmpty();
    }
}
