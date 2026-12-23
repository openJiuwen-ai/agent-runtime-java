/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * Verifies the link mTLS profile: the modes, the profile file and the endpoint rules of the agentserver role.
 */
class LinkMtlsProfileTest {

    @TempDir
    Path directory;

    @Test
    void theModeIsOffWithoutTheEnvironmentOrWithAnUnknownValue() {
        assertThat(LinkMtlsProfile.load(name -> null).enabled()).isFalse();
        assertThat(LinkMtlsProfile.load(name -> LinkMtlsProfile.MODE_ENVIRONMENT.equals(name) ? "sometimes"
                : null).enabled()).isFalse();
        assertThat(LinkMtlsProfile.load(name -> LinkMtlsProfile.MODE_ENVIRONMENT.equals(name) ? ""
                : null).enabled()).isFalse();
    }

    @Test
    void aProfileNamesTheRoleTheMaterialAndThePeers() throws IOException {
        Path profileFile = writeProfile("""
                {"version": 1, "role": "agentserver",
                 "peers": {"gateway": ["aa-bb"], "manager": ["cc-dd"], "runtime": ["ee-ff"]},
                 "tls": {"cert": "cert.pem", "key": "key.pem", "ca": "ca.pem"}}""");
        LinkMtlsProfile profile = profileOf("enforce", profileFile);

        assertThat(profile.enabled()).isTrue();
        assertThat(profile.enforcing()).isTrue();
        assertThat(profile.role()).isEqualTo("agentserver");
        assertThat(profile.peers()).isEqualTo(Map.of("gateway", Set.of("aa-bb"), "manager", Set.of("cc-dd"),
                "runtime", Set.of("ee-ff")));
        assertThat(profile.certFile()).isEqualTo(Path.of("cert.pem"));
        assertThat(profile.keyFile()).isEqualTo(Path.of("key.pem"));
        assertThat(profile.caFile()).isEqualTo(Path.of("ca.pem"));
    }

    @Test
    void aProfileThatCannotBeReadKeepsTheLinkOff() {
        assertThat(profileOf("enforce", directory.resolve("missing.json")).enabled()).isFalse();
    }

    @Test
    void theAgentserverAcceptsGatewayCallsAndTheHealthProbeOfEveryPeer() throws IOException {
        LinkMtlsProfile profile = profileOf("enforce", writeProfile("""
                {"role": "agentserver",
                 "peers": {"gateway": ["gw-1"], "manager": ["mgr-1"], "runtime": ["rt-1"]}}"""));

        assertThat(profile.allows("/api/v1/workspace/tree", "gw-1")).isTrue();
        assertThat(profile.allows("/api/v1/health", "gw-1")).isTrue();
        assertThat(profile.allows("/api/v1/health", "mgr-1")).isTrue();
        assertThat(profile.allows("/api/v1/health", "rt-1")).isTrue();
        // Everything but the health probe comes from the gateway only.
        assertThat(profile.allows("/api/v1/workspace/tree", "mgr-1")).isFalse();
        assertThat(profile.allows("/api/v1/workspace/tree", "rt-1")).isFalse();
        // An unknown peer and a request without a client certificate are refused.
        assertThat(profile.allows("/api/v1/workspace/tree", "unknown")).isFalse();
        assertThat(profile.allows("/api/v1/workspace/tree", null)).isFalse();
    }

    @Test
    void theObserveModeLetsAnUnknownPeerThroughAndTheOffModeIgnoresEverything() throws IOException {
        LinkMtlsProfile observe = profileOf("observe", writeProfile("{\"role\": \"agentserver\", \"peers\": {}}"));
        assertThat(observe.allows("/api/v1/workspace/tree", null)).isFalse();
        assertThat(observe.allows("/api/v1/workspace/tree", "gw-1")).isFalse();

        assertThat(LinkMtlsProfile.load(name -> null).allows("/api/v1/health", null)).isTrue();
    }

    private LinkMtlsProfile profileOf(String mode, Path profileFile) {
        return LinkMtlsProfile.load(name -> switch (name) {
            case LinkMtlsProfile.MODE_ENVIRONMENT -> mode;
            case LinkMtlsProfile.PROFILE_ENVIRONMENT -> profileFile.toString();
            default -> null;
        });
    }

    private Path writeProfile(String json) throws IOException {
        Path file = directory.resolve("profile.json");
        Files.writeString(file, json);
        return file;
    }
}
