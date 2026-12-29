/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.List;
import java.util.Optional;

/**
 * Port of foundation/security/interfaces.py {@code ICertificateManager}: entry, storage, lookup and
 * deletion of keys and certificates (shared by clients and servers). Python's async methods are
 * blocking here.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li><b>Self</b>: holds its own key pair per purpose; the private key is stored protected and never
 *   leaves the node; the public key can be exported for the handshake.</li>
 *   <li><b>Peer</b>: records peer public keys (= confirmed pairing), reads them on demand, unbinds
 *   and deletes them.</li>
 * </ul>
 * Server (e.g. Manager): own purpose {@code sign} (signs configuration) and stores each client's
 * {@code encrypt} public key (to encrypt what it sends). Client (e.g. Gateway): own purpose
 * {@code encrypt} (decrypts what it receives) and stores the server's {@code sign} public key
 * (to verify signatures).
 *
 * @since 2026-12-18
 */
public interface ICertificateManager {
    /**
     * Returns the local key pair of a purpose, creating it if needed.
     *
     * @param purpose purpose
     * @return key pair
     */
    KeyPair getOrCreateKeypair(String purpose);

    /**
     * Exports the local public key of a purpose.
     *
     * @param purpose purpose
     * @return raw public key
     */
    byte[] exportPublic(String purpose);

    /**
     * Records and stores a peer public key; returns its fingerprint (used to confirm pairing).
     *
     * @param peerId peer id
     * @param purpose purpose
     * @param publicKey raw public key
     * @param algorithm algorithm, default empty
     * @param keyVersion key version, default {@code v1}
     * @return fingerprint
     */
    String savePeerKey(String peerId, String purpose, byte[] publicKey, String algorithm, String keyVersion);

    /**
     * {@link #savePeerKey(String, String, byte[], String, String)} with default algorithm and version.
     *
     * @param peerId peer id
     * @param purpose purpose
     * @param publicKey raw public key
     * @return fingerprint
     */
    default String savePeerKey(String peerId, String purpose, byte[] publicKey) {
        return savePeerKey(peerId, purpose, publicKey, "", "v1");
    }

    /**
     * Loads a peer public key.
     *
     * @param peerId peer id
     * @param purpose purpose
     * @return peer key, empty when not bound
     */
    Optional<PeerKey> loadPeerKey(String peerId, String purpose);

    /**
     * Deletes the peer keys of one purpose, or all purposes when {@code purpose} is {@code null}.
     *
     * @param peerId peer id
     * @param purpose purpose, or {@code null}
     */
    void deletePeerKey(String peerId, String purpose);

    /**
     * Lists peer keys, optionally filtered by purpose.
     *
     * @param purpose purpose, or {@code null} for all
     * @return peer keys
     */
    List<PeerKey> listPeerKeys(String purpose);
}
