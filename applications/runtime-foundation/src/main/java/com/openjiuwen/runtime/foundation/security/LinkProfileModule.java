/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Port of the module-level constants and functions of foundation/security/link_profile.py.
 *
 * <p>Manager-independent, deployment-owned link identity and endpoint contract. The profile is
 * trusted local configuration (never accepted from HTTP). Peers are identified by the DER
 * fingerprint of the certificate authenticated by TLS, not by a caller-provided identity header.
 * Private keys remain in files.
 *
 * <p>{@link #loadServiceIdentity(String)} reads the process environment and is therefore an
 * instance method of this Spring bean; every other function is a pure static helper.
 *
 * @since 2026-12-18
 */
@Component
public class LinkProfileModule {
    /** Explicit profile override, reserved for the deployment helper and isolated tests. */
    public static final String PROFILE_ENV = "JIUWENSWARM_LINK_MTLS_PROFILE";

    /** Internal installation layout, not another customer environment variable. */
    public static final Path DEFAULT_IDENTITY_ROOT = Paths.get("/etc/jiuwenswarm/link-mtls");

    /** Request-scope key under which the TLS layer stores the peer certificate DER. */
    public static final String PEER_CERT_SCOPE = "jiuwenswarm.peer_certificate";

    /** Service roles of the current mTLS contract. */
    public static final Set<String> ROLES = Set.of("gateway", "runtime", "agentserver", "manager", "web-server");

    private static final String DNS_LABEL = "[a-z0-9](?:[a-z0-9-]*[a-z0-9])?";
    private static final Pattern DNS_LABEL_PATTERN = Pattern.compile(DNS_LABEL);
    private static final Pattern DNS_DOMAIN_PATTERN = Pattern.compile(DNS_LABEL + "(?:\\." + DNS_LABEL + ")*");

    private final Function<String, String> env;

    /**
     * Creates the bean reading the real process environment ({@code os.getenv}).
     */
    public LinkProfileModule() {
        this(System::getenv);
    }

    /**
     * Creates the bean with an explicit environment lookup (tests).
     *
     * @param env environment lookup returning {@code null} for unset variables
     */
    public LinkProfileModule(Function<String, String> env) {
        this.env = env;
    }

    /**
     * Validates a service role from the current mTLS contract.
     *
     * @param role role name
     * @return the role
     * @throws LinkProfileError for unknown roles
     */
    public static String canonicalRole(String role) {
        if (role == null || !ROLES.contains(role)) {
            throw new LinkProfileError("unknown service role");
        }
        return role;
    }

    /**
     * Directory of one role below an identity root.
     *
     * @param root identity root
     * @param role role
     * @return {@code root/role}
     */
    public static Path roleDirectory(Path root, String role) {
        return root.resolve(canonicalRole(role));
    }

    /**
     * Installed profile path of a role.
     *
     * @param role role
     * @param root identity root, or {@code null} for {@link #DEFAULT_IDENTITY_ROOT}
     * @return {@code root/role/profile.json}
     */
    public static Path installedProfilePath(String role, Path root) {
        return roleDirectory(root != null ? root : DEFAULT_IDENTITY_ROOT, role).resolve("profile.json");
    }

    /**
     * Installed profile path below {@link #DEFAULT_IDENTITY_ROOT}.
     *
     * @param role role
     * @return profile path
     */
    public static Path installedProfilePath(String role) {
        return installedProfilePath(role, null);
    }

    /**
     * Loads an installed identity, never bootstrapping or rotating it during startup.
     *
     * <p>The explicit override is reserved for the deployment helper and isolated tests. A bad
     * override must fail, not fall back to a different installed identity. The expected role is
     * supplied by code, never inferred from the file.
     *
     * @param role expected role
     * @return loaded profile
     * @throws LinkProfileError when the identity is missing or invalid
     */
    public LinkProfile loadServiceIdentity(String role) {
        String checked = canonicalRole(role);
        String override = PyCompat.env(env, PROFILE_ENV);
        Path path = !override.isEmpty() ? Paths.get(override) : installedProfilePath(checked);
        if (!PyCompat.isFile(path)) {
            throw new LinkProfileError(checked + " link identity is not installed at " + path
                    + "; enable certificate deployment with the matching deployment tool");
        }
        return LinkProfile.load(path.toString(), Set.of(checked), env);
    }

    /**
     * SHA-256 hex fingerprint of a DER certificate.
     *
     * @param der DER bytes
     * @return lower-case hex digest
     */
    public static String fingerprint(byte[] der) {
        return sha256Hex(der);
    }

    /**
     * Fingerprint of a PEM certificate file after checking its validity period.
     *
     * @param path PEM file
     * @return SHA-256 of the DER encoding
     * @throws LinkProfileError when the certificate is invalid or not currently valid
     * @throws UncheckedIOException when the file cannot be read (Python {@code OSError})
     */
    public static String certFingerprint(String path) {
        X509Certificate certificate;
        try {
            certificate = TlsMaterial.loadPemCertificate(Files.readAllBytes(Paths.get(path)));
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        } catch (CertificateException exc) {
            throw new LinkProfileError("link certificate cannot be parsed", exc);
        }
        checkValidity(certificate);
        try {
            return fingerprint(certificate.getEncoded());
        } catch (CertificateEncodingException exc) {
            throw new LinkProfileError("link certificate cannot be encoded", exc);
        }
    }

    /**
     * Rejects certificates outside their validity period.
     *
     * @param certificate certificate
     */
    static void checkValidity(X509Certificate certificate) {
        if (!TlsMaterial.isCurrentlyValid(certificate, Instant.now())) {
            throw new LinkProfileError("link certificate is not currently valid");
        }
    }

    /**
     * Validates a {@code host:port} authority and returns its lower-cased netloc (Python {@code _authority}).
     *
     * @param value candidate authority (must be a non-empty string without whitespace)
     * @return canonical authority
     * @throws LinkProfileError when the value is not exactly host:port
     */
    static String authority(Object value) {
        if (!(value instanceof String) || ((String) value).isEmpty() || hasSpace((String) value)) {
            throw new LinkProfileError("endpoint authority must be host:port");
        }
        UrlSplit parsed = UrlSplit.split(UrlSplit.unsplit("", (String) value, "", "", ""));
        boolean valid;
        try {
            // Short-circuit like Python: the port is only parsed when a host name exists.
            valid = parsed.hostname().isPresent()
                    && isNonZero(parsed.port())
                    && !(PyCompat.truthy(parsed.username().orElse(""))
                    || PyCompat.truthy(parsed.password().orElse(""))
                    || !parsed.path().isEmpty()
                    || !parsed.query().isEmpty()
                    || !parsed.fragment().isEmpty());
        } catch (IllegalArgumentException exc) {
            throw new LinkProfileError("invalid endpoint port", exc);
        }
        if (!valid) {
            throw new LinkProfileError("endpoint authority must be host:port without scheme or path");
        }
        return parsed.netloc().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isNonZero(OptionalInt port) {
        return port.isPresent() && port.getAsInt() != 0;
    }

    private static boolean hasSpace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (PyCompat.isSpace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The declared authority plus its same-namespace Kubernetes DNS aliases (Python {@code _managed_authorities}).
     *
     * @param authority declared authority, may be {@code null}
     * @param env environment lookup ({@code POD_NAMESPACE}, {@code AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN})
     * @return accepted authorities
     */
    static Set<String> managedAuthorities(Object authority, Function<String, String> env) {
        Set<String> out = new LinkedHashSet<>();
        if (!PyCompat.truthy(authority)) {
            return out;
        }
        String canonical = authority(authority);
        int colon = canonical.indexOf(':');
        String service = colon >= 0 ? canonical.substring(0, colon) : canonical;
        String port = colon >= 0 ? canonical.substring(colon + 1) : "";
        String namespace = PyCompat.env(env, "POD_NAMESPACE");
        String rawDomain = env.apply("AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN");
        String domain = PyCompat.strip(rawDomain == null ? "cluster.local" : rawDomain);
        out.add(canonical);
        if (DNS_LABEL_PATTERN.matcher(service).matches()
                && DNS_LABEL_PATTERN.matcher(namespace).matches()
                && DNS_DOMAIN_PATTERN.matcher(domain).matches()) {
            String local = service + "." + namespace;
            out.add(local + ":" + port);
            out.add(local + ".svc:" + port);
            out.add(local + ".svc." + domain + ":" + port);
        }
        return out;
    }

    /**
     * Lower-case hex SHA-256.
     *
     * @param data bytes
     * @return digest hex
     */
    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }
}
