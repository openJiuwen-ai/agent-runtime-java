/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;

import java.io.IOException;
import java.net.Socket;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.util.List;
import java.util.Set;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * Port of manager_server/security/link_mtls.py ({@code ManagerLinkMTLSConfig.target}: the
 * {@code PinnedAsyncTransport(profile, role, expected_fingerprints, ca_file)} built for one instance binding).
 *
 * <p>Python sends the DNS-pinned A2A credential sync ({@code a2a_discovery._pinned_request}) through the same
 * {@code httpx} client as every other request, so in enforce mode the pinned connection goes through the pinned link
 * transport: it dials the validated address, uses the original host for SNI and host name verification
 * ({@code sni_hostname}), and checks the peer certificate against the binding fingerprint before any header is sent.
 * The foundation {@code PinnedAsyncTransport} only exposes a URL-based {@code send}; this record carries the same
 * inputs so the Manager can run the identical checks on a socket connected to an explicit address.
 *
 * @param profile Manager link profile
 * @param role role the peer must authenticate as ({@code gateway} / {@code runtime})
 * @param expectedFingerprints instance-binding pins of the peer certificate
 * @param caFile trust bundle of the binding
 * @since 2026-12-18
 */
public record LinkMtlsPeerPin(LinkProfile profile, String role, Set<String> expectedFingerprints, String caFile) {
    /**
     * Key of this pin in {@link ManagerLinkTarget#clientKwargs()} (Java only; Python reaches the same data through
     * the {@code transport} entry).
     */
    public static final String CLIENT_KWARG = "peer_pin";

    /**
     * Canonical constructor; copies the pins.
     *
     * @param profile Manager link profile
     * @param role role the peer must authenticate as
     * @param expectedFingerprints instance-binding pins
     * @param caFile trust bundle of the binding
     */
    public LinkMtlsPeerPin {
        expectedFingerprints = Set.copyOf(expectedFingerprints);
    }

    /**
     * Re-checks that the profile is still current (Python {@code profile.current()} before a request and per
     * received chunk).
     *
     * @throws LinkProfileError when the profile was revoked or rotated away
     */
    public void recheck() {
        profile.current();
    }

    /**
     * Opens the pinned TLS session on an already connected socket and authenticates the peer before returning.
     *
     * @param plain TCP socket connected to the pinned address
     * @param host original host name: SNI and host name verification ({@code sni_hostname})
     * @param port target port
     * @return TLS socket whose peer passed CA, host name and fingerprint checks
     * @throws IOException on handshake failures (including host name mismatches)
     * @throws LinkProfileError when the profile is revoked or the peer certificate is not the bound one
     */
    public SSLSocket handshake(Socket plain, String host, int port) throws IOException {
        profile.current();
        SSLSocket socket = (SSLSocket) profile.sslContext(caFile).getSocketFactory()
                .createSocket(plain, host, port, true);
        SSLParameters parameters = LinkMtlsClientContext.clientParameters();
        if (!isIpLiteral(host)) {
            parameters.setServerNames(List.of(new SNIHostName(host)));
        }
        socket.setSSLParameters(parameters);
        socket.startHandshake();
        Certificate[] chain = socket.getSession().getPeerCertificates();
        byte[] der;
        try {
            der = chain.length == 0 ? null : chain[0].getEncoded();
        } catch (CertificateEncodingException exc) {
            socket.close();
            throw new IOException("peer certificate cannot be encoded", exc);
        }
        try {
            // Same check as the trace hook of PinnedAsyncTransport on connection.start_tls.complete.
            profile.verifyPeer(der, Set.of(role), expectedFingerprints);
        } catch (LinkProfileError exc) {
            socket.close();
            throw exc;
        }
        return socket;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || !octet.chars().allMatch(Character::isDigit)) {
                return false;
            }
        }
        return true;
    }
}
