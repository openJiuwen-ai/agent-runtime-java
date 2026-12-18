/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;

/**
 * Port of foundation/security/link_transport.py {@code PeerCertificateH11Protocol}.
 *
 * <p>TLS peer extraction at the transport boundary, before HTTP business data. Python subclasses
 * the uvicorn H11 protocol to attach the authenticated peer certificate to every request scope of
 * a connection; no client header can set this value. Java servers obtain the certificate from the
 * TLS session (or the servlet attribute {@value #SERVLET_CERTIFICATE_ATTRIBUTE}) and attach it to
 * the scope with {@link #withPeer(Map, byte[])} before calling {@link LinkProfile#authorize}.
 *
 * @since 2026-12-18
 */
public final class PeerCertificateH11Protocol {
    /** Servlet request attribute holding the client certificate chain. */
    public static final String SERVLET_CERTIFICATE_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";

    private PeerCertificateH11Protocol() {
    }

    /**
     * DER of the authenticated peer certificate of a TLS session ({@code getpeercert(binary_form=True)}).
     *
     * @param session TLS session, may be {@code null} for plaintext connections
     * @return DER bytes, empty when no certificate was authenticated
     */
    public static Optional<byte[]> peerCertificate(SSLSession session) {
        if (session == null) {
            return Optional.empty();
        }
        try {
            Certificate[] chain = session.getPeerCertificates();
            return chain.length == 0 ? Optional.empty() : Optional.of(chain[0].getEncoded());
        } catch (SSLPeerUnverifiedException | CertificateEncodingException exc) {
            return Optional.empty();
        }
    }

    /**
     * DER of the first certificate of a servlet {@code X509Certificate[]} attribute.
     *
     * @param attribute attribute value, may be {@code null}
     * @return DER bytes, empty when absent
     */
    public static Optional<byte[]> peerCertificate(Object attribute) {
        if (!(attribute instanceof X509Certificate[]) || ((X509Certificate[]) attribute).length == 0) {
            return Optional.empty();
        }
        try {
            return Optional.of(((X509Certificate[]) attribute)[0].getEncoded());
        } catch (CertificateEncodingException exc) {
            return Optional.empty();
        }
    }

    /**
     * Per-connection scope attachment: a copy of {@code scope} with the peer certificate set.
     *
     * @param scope request scope
     * @param peer peer certificate DER, or {@code null} when none was authenticated
     * @return new scope map
     */
    public static Map<String, Object> withPeer(Map<String, Object> scope, byte[] peer) {
        Map<String, Object> copy = new HashMap<>(scope);
        copy.put(LinkProfileModule.PEER_CERT_SCOPE, peer);
        return copy;
    }
}
