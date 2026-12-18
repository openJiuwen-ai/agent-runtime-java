/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkMtlsConfig;
import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;
import com.openjiuwen.runtime.foundation.security.MTLSDeploymentIdentity;

import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.UriUtils;

/**
 * Port of agent_runtime/link_mtls.py {@code LinkMTLSConfig}.
 *
 * <p>Immutable (frozen dataclass) mTLS configuration of the Runtime's internal HTTP/SSE links. Default
 * {@code off} keeps plain HTTP; {@code observe} only preflights the material; {@code enforce} enables HTTPS,
 * mutual TLS, binding header checks and the AgentServer Secret mount. Errors are
 * {@link LinkProfileError} (Python {@code LinkMTLSError} alias).
 *
 * @param mode link mode
 * @param profile pinned deployment profile (enforce only), may be {@code null}
 * @param caFile CA bundle path, may be {@code null}
 * @param certFile local certificate path, may be {@code null}
 * @param keyFile local private key path, may be {@code null}
 * @param identity deployment identity, may be {@code null}
 * @param agentserverSecret Kubernetes Secret name of the AgentServer material ({@code ""} when unset)
 * @param headlessService AgentServer headless service
 * @param clusterDomain cluster DNS domain
 * @param mountDir material mount directory in AgentServer Pods
 */
public record LinkMTLSConfig(
        LinkMTLSMode mode,
        LinkProfile profile,
        String caFile,
        String certFile,
        String keyFile,
        MTLSDeploymentIdentity identity,
        String agentserverSecret,
        String headlessService,
        String clusterDomain,
        String mountDir) {

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime.link_mtls");

    private static final String PEM_HEADER = "-----BEGIN CERTIFICATE-----";
    private static final String PEM_FOOTER = "-----END CERTIFICATE-----";
    private static final String SERVLET_PEER_CERT_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";

    /**
     * Python {@code LinkMTLSConfig(mode)} with every other field at its default.
     *
     * @param mode link mode
     */
    public LinkMTLSConfig(LinkMTLSMode mode) {
        this(mode, null, null, null, null, null, "", LinkMtls.DEFAULT_HEADLESS_SERVICE,
                LinkMtls.DEFAULT_CLUSTER_DOMAIN, LinkMtls.DEFAULT_MOUNT_DIR);
    }

    /**
     * Copy with another identity ({@code LinkMTLSConfig(**{**config.__dict__, "identity": ...})}).
     *
     * @param newIdentity identity
     * @return copy
     */
    public LinkMTLSConfig withIdentity(MTLSDeploymentIdentity newIdentity) {
        return new LinkMTLSConfig(mode, profile, caFile, certFile, keyFile, newIdentity, agentserverSecret,
                headlessService, clusterDomain, mountDir);
    }

    private static String env(Function<String, String> env, String name) {
        String value = env.apply(name);
        return value == null ? "" : value.strip();
    }

    /**
     * Reads the configuration from the process environment.
     *
     * @return configuration
     * @throws LinkProfileError on a bad mode, or when enforce cannot load the installed identity
     */
    public static LinkMTLSConfig fromEnv() {
        return fromEnv(System::getenv);
    }

    /**
     * Reads the configuration from an environment lookup (tests inject a map).
     *
     * @param env environment lookup
     * @return configuration
     * @throws LinkProfileError on a bad mode, or when enforce cannot load the installed identity
     */
    public static LinkMTLSConfig fromEnv(Function<String, String> env) {
        String modeEnv = LinkMtlsConfig.MODE_ENV;
        LinkMTLSMode mode;
        try {
            String raw = env(env, modeEnv);
            mode = LinkMTLSMode.fromValue(raw.isEmpty() ? "off" : raw);
        } catch (IllegalArgumentException exc) {
            throw new LinkProfileError(modeEnv + " must be off, observe or enforce", exc);
        }
        String secret = env(env, LinkMtls.AGENTSERVER_SECRET_ENV);
        String headless = orDefault(env(env, LinkMtls.AGENTSERVER_HEADLESS_SERVICE_ENV),
                LinkMtls.DEFAULT_HEADLESS_SERVICE);
        String domain = orDefault(env(env, LinkMtls.CLUSTER_DOMAIN_ENV), LinkMtls.DEFAULT_CLUSTER_DOMAIN);
        String mount = orDefault(env(env, LinkMtls.AGENTSERVER_MOUNT_DIR_ENV), LinkMtls.DEFAULT_MOUNT_DIR);
        LinkMTLSConfig shared = new LinkMTLSConfig(mode, null, null, null, null, null, secret, headless, domain,
                mount);
        if (mode == LinkMTLSMode.OFF) {
            return shared;
        }
        LinkProfile profile;
        try {
            profile = new LinkProfileModule(env).loadServiceIdentity("runtime");
        } catch (IllegalArgumentException | UncheckedIOException exc) {
            // Python catches (ValueError, OSError): LinkProfileError is a ValueError.
            if (mode == LinkMTLSMode.ENFORCE) {
                throw new LinkProfileError(exc.getMessage(), exc);
            }
            LOG.warn("link mTLS observe preflight failed: {}", exc.getMessage());
            return shared;
        }
        if (mode == LinkMTLSMode.OBSERVE) {
            LOG.info("link mTLS observe material preflight passed; business transport unchanged");
            return shared;
        }
        return new LinkMTLSConfig(mode, profile, profile.caFile(), profile.certFile(), profile.keyFile(),
                new MTLSDeploymentIdentity(profile.mtlsDeploymentId(), profile.mtlsBindingId(),
                        profile.mtlsBindingEpoch()),
                secret, headless, domain, mount);
    }

    private static String orDefault(String value, String fallback) {
        return value.isEmpty() ? fallback : value;
    }

    /**
     * Resolves an endpoint for {@code role}.
     *
     * @param url endpoint
     * @param role target role
     * @return resolved URL
     * @throws LinkProfileError when the endpoint is not acceptable
     */
    public String resolveEndpoint(String url, String role) {
        if (profile != null) {
            return profile.endpoint(url, role, enforced());
        }
        requireSecureUrl(url, role + " URL");
        return url;
    }

    /**
     * HTTP client options for {@code role} (empty unless enforced).
     *
     * @param role target role
     * @return client options (the {@code transport} entry when enforced)
     * @throws LinkProfileError when enforce has no pinned profile
     */
    public Map<String, Object> clientKwargs(String role) {
        if (!enforced()) {
            return new LinkedHashMap<>();
        }
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned deployment profile");
        }
        return profile.clientKwargs(role);
    }

    /**
     * Authorizes an inbound request (no-op unless enforced).
     *
     * @param scope request scope: {@code path} and {@link LinkProfileModule#PEER_CERT_SCOPE} (DER bytes)
     * @param headers request headers
     * @throws LinkProfileError when the request is not authorized
     */
    public void authorizeRequest(Map<String, Object> scope, Map<String, String> headers) {
        if (enforced()) {
            if (profile == null) {
                throw new LinkProfileError("enforce requires a pinned deployment profile");
            }
            profile.authorize(scope, headers);
        }
    }

    /**
     * Authorizes an inbound servlet request (no-op unless enforced). Builds the ASGI-like scope: the decoded
     * path without the context path and the DER of the authenticated TLS peer certificate.
     *
     * @param request servlet request
     * @throws LinkProfileError when the request is not authorized
     */
    public void authorizeRequest(HttpServletRequest request) {
        if (!enforced()) {
            return;
        }
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("path", UriUtils.decode(uri, StandardCharsets.UTF_8));
        Object certs = request.getAttribute(SERVLET_PEER_CERT_ATTRIBUTE);
        if (certs instanceof X509Certificate[] chain && chain.length > 0) {
            try {
                scope.put(LinkProfileModule.PEER_CERT_SCOPE, chain[0].getEncoded());
            } catch (java.security.cert.CertificateEncodingException exc) {
                throw new LinkProfileError("authenticated TLS peer certificate cannot be parsed", exc);
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            headers.putIfAbsent(name.toLowerCase(Locale.ROOT), request.getHeader(name));
        }
        authorizeRequest(scope, headers);
    }

    /**
     * Whether the mode is {@code enforce}.
     *
     * @return true when enforced
     */
    public boolean enforced() {
        return mode == LinkMTLSMode.ENFORCE;
    }

    /**
     * Client TLS context trusting {@link #caFile()} and presenting {@link #certFile()}/{@link #keyFile()}
     * (Python {@code ssl.create_default_context(SERVER_AUTH, cafile)} + {@code load_cert_chain}).
     *
     * <p>Java SSLContexts do not carry hostname checking; callers must set
     * {@code SSLParameters.setEndpointIdentificationAlgorithm("HTTPS")} (the JDK HttpClient does by default) to
     * match Python's {@code check_hostname=True}. Java 17 enables only TLS 1.2+ by default, matching
     * {@code minimum_version = TLSv1_2}.
     *
     * @return the context, or empty when any of the three files is not configured
     * @throws UncheckedIOException when a file cannot be read
     * @throws IllegalArgumentException when the material cannot be loaded (Python {@code ssl.SSLError})
     */
    public Optional<SSLContext> clientSslContext() {
        if (isBlank(caFile) || isBlank(certFile) || isBlank(keyFile)) {
            return Optional.empty();
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int index = 0;
            for (Certificate ca : readCertificates(factory, caFile)) {
                trust.setCertificateEntry("ca-" + index++, ca);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            List<Certificate> chain = new ArrayList<>(readCertificates(factory, certFile));
            char[] password = new char[0];
            KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
            keys.load(null, null);
            keys.setKeyEntry("client", readPrivateKey(keyFile), password, chain.toArray(new Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keys, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            return Optional.of(context);
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        } catch (GeneralSecurityException exc) {
            throw new IllegalArgumentException("cannot load link mTLS client material: " + exc.getMessage(), exc);
        }
    }

    private static Collection<? extends Certificate> readCertificates(CertificateFactory factory, String path)
            throws IOException, GeneralSecurityException {
        try (var in = Files.newInputStream(Path.of(path))) {
            return factory.generateCertificates(in);
        }
    }

    private static PrivateKey readPrivateKey(String path) throws IOException, GeneralSecurityException {
        try (Reader reader = Files.newBufferedReader(Path.of(path), StandardCharsets.UTF_8);
                PEMParser parser = new PEMParser(reader)) {
            Object parsed = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
            if (parsed instanceof PEMKeyPair pair) {
                return converter.getPrivateKey(pair.getPrivateKeyInfo());
            }
            if (parsed instanceof PrivateKeyInfo info) {
                return converter.getPrivateKey(info);
            }
            throw new java.security.spec.InvalidKeySpecException("no unencrypted PEM private key in " + path);
        }
    }

    /**
     * Server TLS options (Python {@code uvicorn_ssl_kwargs}); empty unless enforced.
     *
     * @return server options of the pinned profile
     * @throws LinkProfileError when enforce has no pinned profile
     */
    public Map<String, Object> uvicornSslKwargs() {
        if (!enforced()) {
            return new LinkedHashMap<>();
        }
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned deployment profile");
        }
        return profile.serverKwargs();
    }

    /**
     * Binding headers for outbound requests.
     *
     * @return headers of the profile (after a revocation re-check), of the identity, or empty
     */
    public Map<String, String> bindingHeaders() {
        if (profile != null) {
            return profile.headers();
        }
        return identity != null ? identity.headers() : new LinkedHashMap<>();
    }

    /**
     * Route metadata added to session routing responses (enforce with an identity only).
     *
     * @return {@code mtls_deployment_id}, {@code mtls_binding_id}, {@code mtls_binding_epoch}, or empty
     */
    public Map<String, Object> routeMetadata() {
        if (!enforced() || identity == null) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mtls_deployment_id", identity.mtlsDeploymentId());
        out.put("mtls_binding_id", identity.mtlsBindingId());
        out.put("mtls_binding_epoch", identity.mtlsBindingEpoch());
        return out;
    }

    /**
     * Header-only validation is refused when enforced.
     *
     * @param headers request headers (unused)
     * @throws LinkProfileError when enforced
     */
    public void validateIncoming(Map<String, String> headers) {
        if (enforced()) {
            throw new LinkProfileError(
                    "header-only validation is unsafe; use authorize_request with TLS peer scope");
        }
    }

    /**
     * Requires an {@code https://} URL when enforced.
     *
     * @param url URL to check
     * @param label label for the error message
     * @throws LinkProfileError when enforced and the scheme is not https
     */
    public void requireSecureUrl(String url, String label) {
        if (enforced() && !"https".equals(urlScheme(url))) {
            throw new LinkProfileError(label + " must use https:// when " + LinkMtlsConfig.MODE_ENV
                    + "=enforce: " + pyRepr(url));
        }
    }

    /**
     * Python {@code urllib.parse.urlsplit(url).scheme} (lower-cased).
     *
     * @param url URL
     * @return scheme or {@code ""}
     */
    static String urlScheme(String url) {
        String text = url == null ? "" : url;
        int start = 0;
        while (start < text.length() && text.charAt(start) <= ' ') {
            start++;
        }
        text = text.substring(start);
        int colon = text.indexOf(':');
        if (colon <= 0 || !isAsciiLetter(text.charAt(0))) {
            return "";
        }
        for (int i = 0; i < colon; i++) {
            char ch = text.charAt(i);
            if (!(isAsciiLetter(ch) || (ch >= '0' && ch <= '9') || ch == '+' || ch == '-' || ch == '.')) {
                return "";
            }
        }
        return text.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }

    private static String pyRepr(String value) {
        return com.openjiuwen.runtime.foundation.configcontract.PyCompat.repr(value);
    }

    /**
     * AgentServer URL for a Pod: plain {@code http://pod_ip} unless enforced; when enforced, the profile's
     * declared agentserver endpoint or the headless-service DNS name over https.
     *
     * @param podId Pod name
     * @param namespace namespace
     * @param port port
     * @param path path (appended verbatim)
     * @param podIp Pod IP
     * @return URL
     */
    public String agentserverUrl(String podId, String namespace, int port, String path, String podIp) {
        if (!enforced()) {
            return "http://" + podIp + ":" + port + path;
        }
        if (profile != null) {
            Object endpoints = profile.current().getOrDefault("endpoints", Collections.emptyMap());
            if (endpoints instanceof Map<?, ?> map && map.containsKey("agentserver")) {
                return profile.endpoint("link://agentserver", "agentserver") + path;
            }
        }
        String hostname = podId + "." + headlessService + "." + namespace + ".svc." + clusterDomain;
        return "https://" + hostname + ":" + port + path;
    }

    /**
     * Environment injected into AgentServer Pods (enforce with an identity only).
     *
     * @return profile/mode/CA/cert/key paths under the mount directory, or empty
     */
    public Map<String, String> agentserverEnv() {
        if (!enforced() || identity == null) {
            return new LinkedHashMap<>();
        }
        String mount = stripTrailingSlashes(mountDir);
        Map<String, String> out = new LinkedHashMap<>();
        out.put(LinkProfileModule.PROFILE_ENV, mount + "/profile.json");
        out.put(LinkMtlsConfig.MODE_ENV, LinkMTLSMode.ENFORCE.value());
        out.put(LinkMtlsConfig.CA_FILE_ENV, mount + "/ca.crt");
        out.put(LinkMtlsConfig.CERT_FILE_ENV, mount + "/tls.crt");
        out.put(LinkMtlsConfig.KEY_FILE_ENV, mount + "/tls.key");
        return out;
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * SHA-256 hex fingerprint of the DER of the local certificate (Python {@code ssl.PEM_cert_to_DER_cert}; no
     * validity check).
     *
     * @return lower-case hex digest, {@code ""} when no certificate file is configured
     * @throws UncheckedIOException when the file cannot be read
     * @throws IllegalArgumentException (Python {@code ValueError}) on a bad PEM encoding
     */
    public String certFingerprint() {
        if (isBlank(certFile)) {
            return "";
        }
        String pem;
        try {
            pem = Files.readString(Path.of(certFile), StandardCharsets.UTF_8);
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
        byte[] der = pemCertToDerCert(pem);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 unavailable", exc);
        }
    }

    private static byte[] pemCertToDerCert(String pem) {
        if (!pem.startsWith(PEM_HEADER)) {
            throw new IllegalArgumentException("Invalid PEM encoding; must start with " + PEM_HEADER);
        }
        String stripped = pem.strip();
        if (!stripped.endsWith(PEM_FOOTER)) {
            throw new IllegalArgumentException("Invalid PEM encoding; must end with " + PEM_FOOTER);
        }
        String body = stripped.substring(PEM_HEADER.length(), stripped.length() - PEM_FOOTER.length());
        return Base64.getMimeDecoder().decode(body);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }
}
