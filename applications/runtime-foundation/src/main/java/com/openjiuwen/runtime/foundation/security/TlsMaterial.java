/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed448PrivateKeyParameters;
import org.bouncycastle.crypto.params.RSAKeyParameters;
import org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory;
import org.bouncycastle.math.ec.FixedPointCombMultiplier;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * PEM/X.509/key helpers with the same encodings as Python {@code cryptography}, plus JSSE context
 * construction equivalent to {@code ssl.create_default_context(cafile=...)} + {@code load_cert_chain}
 * (Java-only helper).
 *
 * @since 2026-12-18
 */
final class TlsMaterial {
    /** TLS protocols allowed on links ({@code minimum_version = TLSv1_2}). */
    static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    private static final char[] STORE_PASSWORD = "link-mtls".toCharArray();
    private static final int PEM_LINE = 64;
    private static final SecureRandom RANDOM = new SecureRandom();

    private TlsMaterial() {
    }

    /**
     * Writes DER as PEM exactly like OpenSSL / {@code cryptography} ({@code \n} line endings, 64 columns).
     *
     * @param type PEM label, e.g. {@code CERTIFICATE}
     * @param der DER bytes
     * @return PEM text ending with a newline
     */
    static String pem(String type, byte[] der) {
        String base64 = Base64.getEncoder().encodeToString(der);
        StringBuilder out = new StringBuilder();
        out.append("-----BEGIN ").append(type).append("-----\n");
        for (int i = 0; i < base64.length(); i += PEM_LINE) {
            out.append(base64, i, Math.min(base64.length(), i + PEM_LINE)).append('\n');
        }
        out.append("-----END ").append(type).append("-----\n");
        return out.toString();
    }

    /**
     * {@code x509.load_pem_x509_certificate}: the first certificate of a PEM document.
     *
     * @param pem PEM bytes
     * @return certificate
     * @throws CertificateException when no certificate can be parsed
     */
    static X509Certificate loadPemCertificate(byte[] pem) throws CertificateException {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(pem));
    }

    /**
     * {@code x509.load_der_x509_certificate}.
     *
     * @param der DER bytes
     * @return certificate
     * @throws CertificateException when the bytes are not a certificate
     */
    static X509Certificate loadDerCertificate(byte[] der) throws CertificateException {
        return loadPemCertificate(der);
    }

    /**
     * Loads every certificate of a PEM file (trust bundle or chain).
     *
     * @param path file path
     * @return certificates in file order
     * @throws IOException when the file cannot be read
     * @throws CertificateException when the content cannot be parsed
     */
    static List<X509Certificate> loadPemCertificates(Path path) throws IOException, CertificateException {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> all =
                factory.generateCertificates(new ByteArrayInputStream(Files.readAllBytes(path)));
        List<X509Certificate> out = new ArrayList<>();
        for (Certificate certificate : all) {
            out.add((X509Certificate) certificate);
        }
        if (out.isEmpty()) {
            throw new CertificateException("no certificate found in PEM file");
        }
        return out;
    }

    /**
     * {@code serialization.load_pem_private_key(data, password=None)} returning PKCS#8 DER.
     *
     * @param pem PEM text
     * @return PKCS#8 private key info
     * @throws IOException when the PEM cannot be parsed or is not an unencrypted private key
     */
    static PrivateKeyInfo loadPemPrivateKeyInfo(String pem) throws IOException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            if (object instanceof PrivateKeyInfo) {
                return (PrivateKeyInfo) object;
            }
            if (object instanceof PEMKeyPair) {
                return ((PEMKeyPair) object).getPrivateKeyInfo();
            }
            throw new IOException("unsupported or encrypted private key PEM");
        }
    }

    /**
     * Converts a PEM private key file into a JCA key.
     *
     * @param path key file
     * @return private key
     * @throws IOException when the key cannot be read or parsed
     */
    static PrivateKey loadPrivateKey(Path path) throws IOException {
        PrivateKeyInfo info = loadPemPrivateKeyInfo(Files.readString(path, StandardCharsets.UTF_8));
        return new JcaPEMKeyConverter().getPrivateKey(info);
    }

    /**
     * DER SubjectPublicKeyInfo derived from a private key (Python
     * {@code key.public_key().public_bytes(DER, SubjectPublicKeyInfo)}).
     *
     * @param info private key
     * @return canonical SPKI DER
     * @throws IOException when the key type is not supported
     */
    static byte[] publicKeyInfoOf(PrivateKeyInfo info) throws IOException {
        AsymmetricKeyParameter key = PrivateKeyFactory.createKey(info);
        AsymmetricKeyParameter pub;
        if (key instanceof RSAPrivateCrtKeyParameters) {
            RSAPrivateCrtKeyParameters rsa = (RSAPrivateCrtKeyParameters) key;
            pub = new RSAKeyParameters(false, rsa.getModulus(), rsa.getPublicExponent());
        } else if (key instanceof ECPrivateKeyParameters) {
            ECPrivateKeyParameters ec = (ECPrivateKeyParameters) key;
            pub = new ECPublicKeyParameters(
                    new FixedPointCombMultiplier().multiply(ec.getParameters().getG(), ec.getD()).normalize(),
                    ec.getParameters());
        } else if (key instanceof Ed25519PrivateKeyParameters) {
            pub = ((Ed25519PrivateKeyParameters) key).generatePublicKey();
        } else if (key instanceof Ed448PrivateKeyParameters) {
            pub = ((Ed448PrivateKeyParameters) key).generatePublicKey();
        } else {
            throw new IOException("unsupported private key type");
        }
        return SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(pub).getEncoded("DER");
    }

    /**
     * Canonical DER SubjectPublicKeyInfo of a certificate (re-encoded like {@code cryptography} does).
     *
     * @param certificate certificate
     * @return SPKI DER
     * @throws IOException when the key cannot be decoded
     */
    static byte[] publicKeyInfoOf(X509Certificate certificate) throws IOException {
        SubjectPublicKeyInfo info = SubjectPublicKeyInfo.getInstance(certificate.getPublicKey().getEncoded());
        return SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(PublicKeyFactory.createKey(info))
                .getEncoded("DER");
    }

    /**
     * {@code not_valid_before_utc <= now < not_valid_after_utc}.
     *
     * @param certificate certificate
     * @param now instant to check
     * @return whether the certificate is valid at {@code now}
     */
    static boolean isCurrentlyValid(X509Certificate certificate, Instant now) {
        Instant before = certificate.getNotBefore().toInstant();
        Instant after = certificate.getNotAfter().toInstant();
        return !before.isAfter(now) && now.isBefore(after);
    }

    /**
     * Builds a JSSE trust manager that trusts exactly the certificates of {@code caFile}.
     *
     * @param caFile CA bundle
     * @return PKIX trust manager
     * @throws IOException when the file cannot be read
     * @throws GeneralSecurityException when the bundle is invalid
     */
    static X509ExtendedTrustManager trustManager(Path caFile) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int index = 0;
        for (X509Certificate certificate : loadPemCertificates(caFile)) {
            store.setCertificateEntry("ca-" + index, certificate);
            index++;
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
        factory.init(store);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509ExtendedTrustManager) {
                return (X509ExtendedTrustManager) manager;
            }
        }
        throw new GeneralSecurityException("no X509 trust manager available");
    }

    /**
     * Builds an SSL context trusting {@code caFile} and presenting {@code certFile}/{@code keyFile}.
     *
     * @param certFile certificate chain PEM
     * @param keyFile private key PEM
     * @param trust trust manager to install
     * @return initialised TLS context
     * @throws IOException when a file cannot be read
     * @throws GeneralSecurityException when the material is invalid
     */
    static SSLContext context(Path certFile, Path keyFile, TrustManager trust)
            throws IOException, GeneralSecurityException {
        List<X509Certificate> chain = loadPemCertificates(certFile);
        PrivateKey key = loadPrivateKey(keyFile);
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setKeyEntry("link", key, STORE_PASSWORD, chain.toArray(new X509Certificate[0]));
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, STORE_PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), new TrustManager[] {trust}, RANDOM);
        return context;
    }

    /**
     * Client-side parameters of {@code ssl.create_default_context}: TLS 1.2+ and hostname checking.
     *
     * @return SSL parameters
     */
    static SSLParameters clientParameters() {
        SSLParameters parameters = new SSLParameters();
        parameters.setProtocols(PROTOCOLS.clone());
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        return parameters;
    }

    /**
     * Server-side parameters equivalent to uvicorn {@code ssl_cert_reqs=CERT_REQUIRED}.
     *
     * @return SSL parameters requiring a client certificate
     */
    static SSLParameters serverParameters() {
        SSLParameters parameters = new SSLParameters();
        parameters.setProtocols(PROTOCOLS.clone());
        parameters.setNeedClientAuth(true);
        return parameters;
    }
}
