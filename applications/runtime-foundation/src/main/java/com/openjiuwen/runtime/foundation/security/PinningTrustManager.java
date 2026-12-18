/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.net.Socket;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Trust manager enforcing {@link LinkProfile#verifyPeer} during the TLS handshake (Java-only helper
 * for {@link PinnedAsyncTransport}).
 *
 * <p>Python verifies the pin in the httpx {@code connection.start_tls.complete} trace hook, before
 * request headers are written. Running the check inside the handshake gives the same guarantee:
 * no HTTP byte is sent to a peer that fails the pin. Chain and hostname validation run first in the
 * delegate, exactly like {@code ssl.create_default_context}.
 *
 * @since 2026-12-18
 */
final class PinningTrustManager extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager delegate;
    private final LinkProfile profile;
    private final String role;
    private final Set<String> expectedFingerprints;
    private final AtomicBoolean checked = new AtomicBoolean(false);

    PinningTrustManager(X509ExtendedTrustManager delegate, LinkProfile profile, String role,
            Set<String> expectedFingerprints) {
        this.delegate = delegate;
        this.profile = profile;
        this.role = role;
        this.expectedFingerprints = expectedFingerprints;
    }

    boolean isChecked() {
        return checked.get();
    }

    private void pin(X509Certificate[] chain) throws CertificateException {
        byte[] der;
        try {
            der = chain == null || chain.length == 0 ? null : chain[0].getEncoded();
        } catch (CertificateEncodingException exc) {
            throw new CertificateException("peer certificate cannot be encoded", exc);
        }
        try {
            profile.verifyPeer(der, Set.of(role), expectedFingerprints);
        } catch (LinkProfileError exc) {
            // Carried as the cause so the transport can re-raise the original LinkProfileError.
            throw new CertificateException(exc.getMessage(), exc);
        }
        checked.set(true);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        delegate.checkServerTrusted(chain, authType, socket);
        pin(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        delegate.checkServerTrusted(chain, authType, engine);
        pin(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkServerTrusted(chain, authType);
        pin(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }
}
