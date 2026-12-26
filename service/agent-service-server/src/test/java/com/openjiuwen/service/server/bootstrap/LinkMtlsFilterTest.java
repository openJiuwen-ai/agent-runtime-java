/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.LinkMtlsProfile;

/**
 * Verifies the filter that identifies the TLS peer by its certificate fingerprint: the gateway passes, an
 * unknown peer is refused in the enforce mode and logged in the observe mode, and the off mode does nothing.
 */
class LinkMtlsFilterTest {

    @Test
    void theGatewayPeerPassesAndAnUnknownPeerIsRefusedInTheEnforceMode() throws Exception {
        LinkMtlsProfile profile = profile("enforce", """
                {"role": "agentserver", "peers": {"gateway": ["%s"]}}""".formatted(fingerprint("gateway-cert")));
        LinkMtlsFilter filter = new LinkMtlsFilter(profile);

        assertThat(passes(filter, "/api/v1/workspace/tree", "gateway-cert")).isTrue();
        assertThat(passes(filter, "/api/v1/health", "gateway-cert")).isTrue();
        assertThat(passes(filter, "/api/v1/workspace/tree", "someone-else")).isFalse();
        assertThat(passes(filter, "/api/v1/workspace/tree", null)).isFalse();
    }

    @Test
    void theObserveModeLogsAndLetsThroughAndTheOffModeDoesNothing() throws Exception {
        assertThat(passes(new LinkMtlsFilter(profile("observe", "{\"role\": \"agentserver\"}")),
                "/api/v1/workspace/tree", "someone-else")).isTrue();
        assertThat(passes(new LinkMtlsFilter(LinkMtlsProfile.load(name -> null)),
                "/api/v1/workspace/tree", null)).isTrue();
    }

    private static boolean passes(LinkMtlsFilter filter, String path, String certificateName) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        if (certificateName != null) {
            X509Certificate certificate = mock(X509Certificate.class);
            when(certificate.getEncoded()).thenReturn(certificateName.getBytes(StandardCharsets.UTF_8));
            request.setAttribute(LinkMtlsFilter.CERTIFICATE_ATTRIBUTE, new X509Certificate[] {certificate});
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (servletRequest, servletResponse) -> { });
        return response.getStatus() != 403;
    }

    private static String fingerprint(String certificateName) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/health");
        X509Certificate certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(certificateName.getBytes(StandardCharsets.UTF_8));
        request.setAttribute(LinkMtlsFilter.CERTIFICATE_ATTRIBUTE, new X509Certificate[] {certificate});
        return LinkMtlsFilter.fingerprintOf(request);
    }

    private static LinkMtlsProfile profile(String mode, String json) throws Exception {
        Path file = Files.createTempFile("link-mtls-profile", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, json);
        return LinkMtlsProfile.load(name -> switch (name) {
            case LinkMtlsProfile.MODE_ENVIRONMENT -> mode;
            case LinkMtlsProfile.PROFILE_ENVIRONMENT -> file.toString();
            default -> null;
        });
    }
}
