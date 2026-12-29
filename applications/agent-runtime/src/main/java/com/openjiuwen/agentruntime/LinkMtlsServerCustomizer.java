/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.nio.file.Path;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.boot.ssl.pem.PemSslStoreBundle;
import org.springframework.boot.ssl.pem.PemSslStoreDetails;
import org.springframework.boot.web.server.ConfigurableWebServerFactory;
import org.springframework.boot.web.server.Ssl;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;

/**
 * Port of the server TLS part of agent_runtime/cli.py ({@code uvicorn.run(..., **link_mtls.uvicorn_ssl_kwargs())}).
 *
 * <p>With {@code JIUWENSWARM_LINK_MTLS_MODE=enforce} the listener serves HTTPS with the pinned profile's
 * certificate and key, trusts the profile CA for client certificates and requires one
 * ({@code ssl_cert_reqs=CERT_REQUIRED} becomes {@link Ssl.ClientAuth#NEED}). In {@code off}/{@code observe} the
 * listener stays plain HTTP, as in Python. The uvicorn {@code http=PeerCertificateH11Protocol} option has no
 * counterpart here: the servlet container already exposes the authenticated peer certificate chain as the
 * {@code jakarta.servlet.request.X509Certificate} request attribute that {@link LinkMTLSConfig#authorizeRequest}
 * reads; {@code ws="none"} needs nothing because the service has no WebSocket endpoints.
 *
 * <p>The material is read once at startup, like uvicorn, which loads the files when the server starts.
 *
 * @since 2026-12-18
 */
@Component
public class LinkMtlsServerCustomizer implements WebServerFactoryCustomizer<ConfigurableWebServerFactory>, Ordered {
    /** Name of the SSL bundle registered on the web server factory. */
    public static final String BUNDLE_NAME = "jiuwenswarm-link-mtls";

    private static final Logger LOG = LoggerFactory.getLogger(LinkMtlsServerCustomizer.class);

    private final LinkMTLSConfig linkMtls;

    /**
     * Creates the customizer.
     *
     * @param linkMtls link mTLS configuration
     */
    public LinkMtlsServerCustomizer(LinkMTLSConfig linkMtls) {
        this.linkMtls = linkMtls;
    }

    /**
     * Runs after Spring Boot's own customizers so the link material wins over any {@code server.ssl.*} setting.
     *
     * @return the lowest precedence
     */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /**
     * Applies the server TLS options of {@link LinkMTLSConfig#uvicornSslKwargs()} (no-op unless enforced).
     *
     * @param factory web server factory
     * @throws LinkProfileError when enforce has no pinned profile or the options are incomplete
     */
    @Override
    public void customize(ConfigurableWebServerFactory factory) {
        Map<String, Object> kwargs = linkMtls.uvicornSslKwargs();
        if (kwargs.isEmpty()) {
            return;
        }
        String caFile = requirePath(kwargs, "ssl_ca_certs");
        String certFile = requirePath(kwargs, "ssl_certfile");
        String keyFile = requirePath(kwargs, "ssl_keyfile");
        PemSslStoreDetails keyStore = PemSslStoreDetails.forCertificates(location(certFile))
            .withPrivateKey(location(keyFile));
        PemSslStoreDetails trustStore = PemSslStoreDetails.forCertificates(location(caFile));
        String[] protocols = LinkProfile.serverSslParameters().getProtocols();
        SslBundle bundle = SslBundle.of(new PemSslStoreBundle(keyStore, trustStore), SslBundleKey.NONE,
            SslOptions.of(null, protocols));
        factory.setSslBundles(new DefaultSslBundleRegistry(BUNDLE_NAME, bundle));
        Ssl ssl = Ssl.forBundle(BUNDLE_NAME);
        ssl.setClientAuth(Ssl.ClientAuth.NEED);
        factory.setSsl(ssl);
        LOG.info("link mTLS enforce: HTTPS listener with required client certificates (cert={}, ca={})",
            certFile, caFile);
    }

    private static String requirePath(Map<String, Object> kwargs, String key) {
        Object value = kwargs.get(key);
        if (!(value instanceof String path) || path.isBlank()) {
            throw new LinkProfileError("link mTLS server option " + key + " is missing");
        }
        return path;
    }

    private static String location(String path) {
        return "file:" + Path.of(path).toAbsolutePath().normalize();
    }
}
