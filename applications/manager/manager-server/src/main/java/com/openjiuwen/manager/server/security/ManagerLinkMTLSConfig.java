/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import com.openjiuwen.manager.server.core.instance.InstanceLinkBindingService;
import com.openjiuwen.manager.server.core.instance.LinkBindingConflict;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkMtlsConfig;
import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Port of manager_server/security/link_mtls.py.
 *
 * <p>Optional multi-instance Manager client configuration for authenticated internal links
 * ({@code ManagerLinkMTLSConfig}).
 *
 * <p>The installed certificate identifies the Manager service. Target instance identity, binding ID,
 * epoch and peer pin come from {@code instance_link_binding}; they are deliberately not inferred from the
 * Manager certificate profile's deployment bootstrap ID.
 *
 * <p>Errors are raised as {@link LinkProfileError} (Python {@code ManagerLinkMTLSError} is an alias of
 * {@code LinkProfileError}).
 *
 * @param mode link mTLS mode
 * @param profile pinned Manager profile (enforce mode only), may be {@code null}
 * @param caFile CA bundle path, may be {@code null}
 * @param certFile Manager certificate path, may be {@code null}
 * @param keyFile Manager private key path, may be {@code null}
 * @since 2026-12-18
 */
public record ManagerLinkMTLSConfig(LinkMTLSMode mode, LinkProfile profile, String caFile, String certFile,
        String keyFile) {
    private static final Logger LOG = LoggerFactory.getLogger(ManagerLinkMTLSConfig.class);
    private static final char[] STORE_PASSWORD = "manager-link-mtls".toCharArray();

    /**
     * Configuration with only a mode (no profile or material).
     *
     * @param mode link mTLS mode
     */
    public ManagerLinkMTLSConfig(LinkMTLSMode mode) {
        this(mode, null, null, null, null);
    }

    /**
     * Reads the configuration from the process environment.
     *
     * @return configuration
     * @throws LinkProfileError for an invalid mode, or when enforce mode cannot load the Manager identity
     */
    public static ManagerLinkMTLSConfig fromEnv() {
        return fromEnv(System::getenv);
    }

    /**
     * Reads the configuration from an environment lookup.
     *
     * @param env environment lookup
     * @return configuration
     * @throws LinkProfileError for an invalid mode, or when enforce mode cannot load the Manager identity
     */
    public static ManagerLinkMTLSConfig fromEnv(Function<String, String> env) {
        LinkMTLSMode mode;
        try {
            String raw = LinkMtls.env(env, LinkMtlsConfig.MODE_ENV);
            mode = LinkMTLSMode.fromValue(raw.isEmpty() ? "off" : raw);
        } catch (IllegalArgumentException exc) {
            throw new LinkProfileError("invalid link mTLS mode", exc);
        }
        if (mode == LinkMTLSMode.OFF) {
            return new ManagerLinkMTLSConfig(mode);
        }
        LinkProfile profile;
        try {
            profile = new LinkProfileModule(env).loadServiceIdentity("manager");
        } catch (IllegalArgumentException | UncheckedIOException exc) {
            if (mode == LinkMTLSMode.ENFORCE) {
                throw new LinkProfileError(exc.getMessage(), exc);
            }
            LOG.warn("manager observe preflight failed: {}", exc.getMessage());
            return new ManagerLinkMTLSConfig(mode);
        }
        if (mode == LinkMTLSMode.OBSERVE) {
            return new ManagerLinkMTLSConfig(mode);
        }
        return new ManagerLinkMTLSConfig(mode, profile, profile.caFile(), profile.certFile(), profile.keyFile());
    }

    /**
     * Resolves an endpoint: through the pinned profile in enforce mode, otherwise unchanged after the
     * HTTPS check.
     *
     * @param url endpoint
     * @param role target role
     * @return resolved URL
     * @throws LinkProfileError when the endpoint is not acceptable
     */
    public String resolveEndpoint(String url, String role) {
        if (profile != null) {
            return profile.endpoint(url, role);
        }
        requireSecureUrl(url, role);
        return url;
    }

    /**
     * Client options for a role.
     *
     * @param role target role
     * @return pinned client options in enforce mode, otherwise empty
     * @throws LinkProfileError when enforce mode has no pinned profile
     */
    public Map<String, Object> clientKwargs(String role) {
        if (!enforced()) {
            return Map.of();
        }
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned manager profile");
        }
        return profile.clientKwargs(role);
    }

    /**
     * mTLS preflight before a Manager instance/binding row exists.
     *
     * <p>Health checks authenticate the shared trust chain and hostname and present the Manager
     * certificate, but cannot pin a target leaf until the instance-specific binding has been registered.
     * Configuration writes always use {@link #target} and its exact database fingerprint.
     *
     * @return {@code {"verify": SSLContext}} in enforce mode, otherwise empty
     * @throws LinkProfileError when enforce mode has no pinned profile or the profile is no longer current
     */
    public Map<String, Object> healthClientKwargs() {
        if (!enforced()) {
            return Map.of();
        }
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned manager profile");
        }
        profile.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("verify", profile.sslContext());
        return out;
    }

    /**
     * Whether the mode is {@code enforce}.
     *
     * @return {@code true} in enforce mode
     */
    public boolean enforced() {
        return mode == LinkMTLSMode.ENFORCE;
    }

    /**
     * Client TLS context (TLS 1.2+, peer verification against {@code caFile}, host name verification, client
     * certificate). The returned {@link LinkMtlsClientContext} enables exactly TLS 1.3/1.2 and the {@code HTTPS}
     * endpoint identification algorithm on every socket and engine it creates (Python
     * {@code minimum_version = TLSv1_2}, {@code check_hostname = True}, {@code verify_mode = CERT_REQUIRED}).
     *
     * @return context, empty when CA, certificate or key path is missing
     * @throws UncheckedIOException when the material cannot be loaded (Python {@code ssl.SSLError}/OSError)
     */
    public Optional<SSLContext> clientSslContext() {
        if (isBlank(caFile) || isBlank(certFile) || isBlank(keyFile)) {
            return Optional.empty();
        }
        try {
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int index = 0;
            for (Certificate certificate : loadCertificates(Paths.get(caFile))) {
                trust.setCertificateEntry("ca-" + index++, certificate);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);

            KeyStore identity = KeyStore.getInstance("PKCS12");
            identity.load(null, null);
            List<Certificate> chain = new ArrayList<>(loadCertificates(Paths.get(certFile)));
            if (chain.isEmpty()) {
                throw new IOException("no certificate found in " + certFile);
            }
            identity.setKeyEntry("manager", loadPrivateKey(Paths.get(keyFile)), STORE_PASSWORD,
                    chain.toArray(new Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(identity, STORE_PASSWORD);

            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            // Python sets minimum_version = TLSv1_2 and check_hostname = True on the context itself; the wrapper
            // applies both to every socket and engine the context creates instead of relying on
            // jdk.tls.disabledAlgorithms or on each HTTP client to enable host name verification.
            return Optional.of(new LinkMtlsClientContext(context));
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        } catch (GeneralSecurityException exc) {
            throw new UncheckedIOException(new IOException("cannot build link mTLS client context", exc));
        }
    }

    private static Collection<? extends Certificate> loadCertificates(Path path)
            throws IOException, GeneralSecurityException {
        try (InputStream in = Files.newInputStream(path)) {
            return CertificateFactory.getInstance("X.509").generateCertificates(in);
        }
    }

    private static PrivateKey loadPrivateKey(Path path) throws IOException {
        Object parsed;
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.US_ASCII);
                PEMParser parser = new PEMParser(reader)) {
            parsed = parser.readObject();
        }
        JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
        if (parsed instanceof PEMKeyPair) {
            return converter.getKeyPair((PEMKeyPair) parsed).getPrivate();
        }
        if (parsed instanceof PrivateKeyInfo) {
            return converter.getPrivateKey((PrivateKeyInfo) parsed);
        }
        throw new IOException("unsupported private key format in " + path);
    }

    /**
     * Rejects non-HTTPS URLs in enforce mode.
     *
     * @param url URL
     * @param label label used in the error message
     * @throws LinkProfileError when enforce mode is active and the scheme is not {@code https}
     */
    public void requireSecureUrl(String url, String label) {
        if (enforced() && !"https".equals(LinkMtls.scheme(url))) {
            throw new LinkProfileError(label + " must use https:// when " + LinkMtlsConfig.MODE_ENV + "=enforce: "
                    + LinkMtls.pyRepr(url));
        }
    }

    /**
     * mTLS binding headers for an instance.
     *
     * @param handler database handler, may be {@code null} outside enforce mode
     * @param clusterId instance key
     * @return binding headers in enforce mode, otherwise empty
     * @throws LinkProfileError when the binding is missing or invalid
     */
    public Map<String, String> bindingHeaders(DbHandler handler, String clusterId) {
        if (!enforced()) {
            return Map.of();
        }
        String jid = clusterId == null ? "" : LinkMtls.pyStrip(clusterId);
        if (handler == null) {
            throw new LinkProfileError("binding database is required in enforce mode");
        }
        Map<String, Object> row = bindingRow(handler, jid);
        return headers(row);
    }

    /**
     * Resolves one instance without coupling the Manager certificate to its ID.
     *
     * @param handler database handler, may be {@code null} outside enforce mode
     * @param clusterId instance key
     * @param role {@code gateway} or {@code runtime}
     * @param endpoint endpoint of the instance
     * @return resolved target; in enforce mode {@code clientKwargs} holds the pinned {@code transport} and the
     *     matching {@link LinkMtlsPeerPin} under {@link LinkMtlsPeerPin#CLIENT_KWARG}
     * @throws LinkProfileError when the role, endpoint or binding is not acceptable
     */
    public ManagerLinkTarget target(DbHandler handler, String clusterId, String role, String endpoint) {
        if (!"gateway".equals(role) && !"runtime".equals(role)) {
            throw new LinkProfileError("Manager target role must be gateway or runtime");
        }
        String resolved = resolveEndpoint(endpoint, role);
        if (!enforced()) {
            return new ManagerLinkTarget(resolved, Map.of(), Map.of());
        }
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned manager profile");
        }
        if (handler == null) {
            throw new LinkProfileError("binding database is required in enforce mode");
        }
        String jid = clusterId == null ? "" : LinkMtls.pyStrip(clusterId);
        Map<String, Object> row = bindingRow(handler, jid);
        String boundEndpoint = text(row.get("mtls_" + role + "_endpoint"));
        String resolvedAuthority = LinkMtls.endpointAuthority(resolved);
        String boundAuthority = LinkMtls.endpointAuthority(boundEndpoint);
        if (!resolvedAuthority.equals(boundAuthority)) {
            List<String> aliases = profile.managedAuthorities(role);
            if (!aliases.contains(resolvedAuthority) || !aliases.contains(boundAuthority)) {
                throw new LinkProfileError(role + " endpoint does not match the active mTLS link binding");
            }
        }
        String fingerprintField = role + "_cert_fingerprint";
        String expectedFingerprint = text(row.get(fingerprintField));
        if (expectedFingerprint.isEmpty()) {
            throw new LinkProfileError("active link binding has no " + role + " certificate fingerprint");
        }
        String trustBundle = trustBundleFile(row);
        Map<String, Object> clientKwargs = new LinkedHashMap<>(
                profile.clientKwargs(role, Set.of(expectedFingerprint), trustBundle));
        // The same pin, usable on a socket dialled to a DNS-pinned address (Python sends _pinned_request through
        // the pinned transport of this target).
        clientKwargs.put(LinkMtlsPeerPin.CLIENT_KWARG,
                new LinkMtlsPeerPin(profile, role, Set.of(expectedFingerprint), trustBundle));
        return new ManagerLinkTarget(resolved, headers(row), clientKwargs);
    }

    private Map<String, Object> bindingRow(DbHandler handler, String jid) {
        if (jid.isEmpty()) {
            throw new LinkProfileError("cluster_id is required");
        }
        String table = LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF.tableName();
        Map<String, Object> row = handler.get(table, Map.of("cluster_id", jid)).orElse(null);
        if (row == null && profile != null) {
            try {
                new InstanceLinkBindingService(handler).adoptDeploymentProfile(jid, profile);
            } catch (LinkBindingConflict | NoSuchElementException exc) {
                // Two Manager workers can observe the missing row together. Accept the winner's committed
                // row; preserve real endpoint or uniqueness conflicts when no row was created for this ID.
                Optional<Map<String, Object>> concurrent = handler.get(table, Map.of("cluster_id", jid));
                if (concurrent.isEmpty()) {
                    throw new LinkProfileError(exc.getMessage(), exc);
                }
            }
            row = handler.get(table, Map.of("cluster_id", jid)).orElse(null);
        }
        if (row == null || !"bound".equals(String.valueOf(row.getOrDefault("status", "")))) {
            throw new LinkProfileError("no active link binding for cluster_id=" + LinkMtls.pyRepr(jid));
        }
        validateManagerIdentity(row);
        return row;
    }

    private void validateManagerIdentity(Map<String, Object> row) {
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned manager profile");
        }
        Object rawData = row.get("data");
        Map<?, ?> data = rawData instanceof Map ? (Map<?, ?>) rawData : Map.of();
        String expected = text(data.get("manager_cert_fingerprint"));
        if (expected.isEmpty()) {
            throw new LinkProfileError("active link binding has no Manager certificate fingerprint");
        }
        if (!LinkProfileModule.certFingerprint(profile.certFile()).equals(expected)) {
            throw new LinkProfileError("installed Manager certificate is not authorized for this instance binding");
        }
    }

    private static Map<String, String> headers(Map<String, Object> row) {
        long epoch = toLong(row.get("mtls_binding_epoch"));
        String mtlsBindingId = text(row.get("mtls_binding_id"));
        if (mtlsBindingId.isEmpty() || epoch <= 0) {
            throw new LinkProfileError("invalid active mTLS link binding");
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put(LinkMtlsConfig.MTLS_BINDING_ID_HEADER, mtlsBindingId);
        out.put(LinkMtlsConfig.MTLS_BINDING_EPOCH_HEADER, Long.toString(epoch));
        return out;
    }

    private String trustBundleFile(Map<String, Object> row) {
        if (profile == null) {
            throw new LinkProfileError("enforce requires a pinned manager profile");
        }
        String reference = text(row.get("trust_bundle_ref"));
        if ("profile://ca".equals(reference)) {
            return profile.caFile();
        }
        if (reference.startsWith("file://")) {
            Path path = Paths.get(reference.substring("file://".length()));
            if (!path.isAbsolute() || !Files.isRegularFile(path)) {
                throw new LinkProfileError("binding trust bundle file is unavailable");
            }
            return path.toString();
        }
        throw new LinkProfileError("unsupported trust bundle reference; mount it and use file:///absolute/path");
    }

    /** Python {@code str(value or "").strip()}. */
    private static String text(Object value) {
        if (!LinkMtls.pyTruthy(value)) {
            return "";
        }
        if (Boolean.TRUE.equals(value)) {
            return "True";
        }
        return LinkMtls.pyStrip(String.valueOf(value));
    }

    /** Python {@code int(value or 0)}. */
    private static long toLong(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return 0L;
        }
        if (Boolean.TRUE.equals(value)) {
            return 1L;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        String textValue = LinkMtls.pyStrip(String.valueOf(value));
        if (textValue.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(textValue);
        } catch (NumberFormatException exc) {
            throw new IllegalArgumentException("invalid literal for int() with base 10: " + LinkMtls.pyRepr(textValue),
                    exc);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }
}
