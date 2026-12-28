/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The optional mTLS of the link between the gateway, the runtime and the Pod (design D9; port of the Python
 * {@code link_mtls_config} and the endpoint rules of {@code link_profile}).
 *
 * <p>The mode and the material come from five deployment environment variables: the mode ({@code off},
 * {@code observe}, {@code enforce}), the profile file and the CA, certificate and key files. The profile is
 * trusted local configuration that names this process's role and the certificate fingerprints of every peer
 * role. A peer is its fingerprint, never a header.
 *
 * <p>The endpoint rules of the {@code agentserver} role: calls to the protocol methods are accepted only
 * from the gateway; the health probe is accepted from the manager, the gateway and the runtime.
 *
 * @since 2026-12-23
 */
public final class LinkMtlsProfile {
    /** Environment variable that selects the mode. */
    public static final String MODE_ENVIRONMENT = "JIUWENSWARM_LINK_MTLS_MODE";

    /** Environment variable that names the profile file. */
    public static final String PROFILE_ENVIRONMENT = "JIUWENSWARM_LINK_MTLS_PROFILE";

    /** Environment variable that names the CA certificate file. */
    public static final String CA_FILE_ENVIRONMENT = "JIUWENSWARM_LINK_MTLS_CA_FILE";

    /** Environment variable that names the certificate file. */
    public static final String CERT_FILE_ENVIRONMENT = "JIUWENSWARM_LINK_MTLS_CERT_FILE";

    /** Environment variable that names the private key file. */
    public static final String KEY_FILE_ENVIRONMENT = "JIUWENSWARM_LINK_MTLS_KEY_FILE";

    private static final Logger LOG = LoggerFactory.getLogger(LinkMtlsProfile.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ROLES = Set.of("gateway", "runtime", "agentserver", "manager");

    /** The path of the health probe, which more roles may call. */
    private static final String HEALTH_PATH = "/api/v1/health";

    private final Mode mode;
    private final Map<String, Set<String>> peers;

    /** The peers inverted: a certificate fingerprint to the roles it belongs to. */
    private final Map<String, Set<String>> byFingerprint;
    private final Path caFile;
    private final Path certFile;
    private final Path keyFile;
    private final String role;

    private LinkMtlsProfile(Mode mode, Map<String, Set<String>> peers, Path caFile, Path certFile, Path keyFile,
            String role) {
        this.mode = mode;
        this.peers = Map.copyOf(peers);
        this.byFingerprint = invert(peers);
        this.caFile = caFile;
        this.certFile = certFile;
        this.keyFile = keyFile;
        this.role = role;
    }

    /** The modes. */
    public enum Mode {
        /** No TLS is configured and no request is checked. */
        OFF,
        /** The peer is identified and reported, but a request from an unknown peer goes through. */
        OBSERVE,
        /** A request from an unknown peer is refused. */
        ENFORCE
    }

    /**
     * Loads the profile of this process.
     *
     * @param environment the environment variables
     * @return the profile; a process in the {@code off} mode, when the mode is missing, unknown or the
     *         material of an enabled mode cannot be read
     */
    public static LinkMtlsProfile load(Function<String, String> environment) {
        Mode mode = modeOf(environment.apply(MODE_ENVIRONMENT));
        if (mode == Mode.OFF) {
            return new LinkMtlsProfile(Mode.OFF, Map.of(), null, null, null, "");
        }
        Path profileFile = file(environment.apply(PROFILE_ENVIRONMENT));
        Path caFile = file(environment.apply(CA_FILE_ENVIRONMENT));
        Path certFile = file(environment.apply(CERT_FILE_ENVIRONMENT));
        Path keyFile = file(environment.apply(KEY_FILE_ENVIRONMENT));
        try {
            if (profileFile == null || !Files.isRegularFile(profileFile)) {
                LOG.warn("[link-mtls] mode {} without a profile file; the link stays off", mode);
                return new LinkMtlsProfile(Mode.OFF, Map.of(), null, null, null, "");
            }
            Map<String, Object> document = JSON.readValue(Files.readString(profileFile),
                    new TypeReference<Map<String, Object>>() { });
            String role = text(document.get("role"));
            Map<String, Set<String>> peers = peers(document.get("peers"));
            // The profile's tls section is trusted local configuration and wins over the environment, the
            // way the Python profile does; the environment fills in what the profile does not name.
            Map<?, ?> tls = document.get("tls") instanceof Map<?, ?> values ? values : Map.of();
            Path profileCa = file(text(tls.get("ca")));
            Path profileCert = file(text(tls.get("cert")));
            Path profileKey = file(text(tls.get("key")));
            LOG.info("[link-mtls] profile loaded: role={} peers={} mode={}", role, peers.size(), mode);
            return new LinkMtlsProfile(mode, peers, profileCa != null ? profileCa : caFile,
                    profileCert != null ? profileCert : certFile, profileKey != null ? profileKey : keyFile,
                    role);
        } catch (IOException | RuntimeException error) {
            LOG.warn("[link-mtls] profile unreadable: {}; the link stays off", error.getMessage());
            return new LinkMtlsProfile(Mode.OFF, Map.of(), null, null, null, "");
        }
    }

    /**
     * Returns whether the TLS material is configured and requests are identified.
     *
     * @return whether the TLS material is configured and requests are identified
     */
    public boolean enabled() {
        return mode != Mode.OFF;
    }

    /**
     * Returns whether a request from an unknown peer is refused.
     *
     * @return whether a request from an unknown peer is refused
     */
    public boolean enforcing() {
        return mode == Mode.ENFORCE;
    }

    /**
     * Returns the role of this process, empty in the off mode.
     *
     * @return the role of this process, empty in the off mode
     */
    public String role() {
        return role;
    }

    /**
     * Returns the CA file, {@code null} in the off mode.
     *
     * @return the CA file, {@code null} in the off mode
     */
    public Path caFile() {
        return caFile;
    }

    /**
     * Returns the certificate file, {@code null} in the off mode.
     *
     * @return the certificate file, {@code null} in the off mode
     */
    public Path certFile() {
        return certFile;
    }

    /**
     * Returns the private key file, {@code null} in the off mode.
     *
     * @return the private key file, {@code null} in the off mode
     */
    public Path keyFile() {
        return keyFile;
    }

    /**
     * Returns the fingerprints per peer role.
     *
     * @return the fingerprints per peer role
     */
    public Map<String, Set<String>> peers() {
        return peers;
    }

    /**
     * Decides whether a request from a peer may go through.
     *
     * @param path the request path, starting with {@code /}
     * @param clientFingerprint the SHA-256 fingerprint of the peer certificate, {@code null} without a
     *                          client certificate
     * @return whether the request may go through
     */
    public boolean allows(String path, String clientFingerprint) {
        if (!enabled() || clientFingerprint == null) {
            return !enabled();
        }
        String normalized = path == null ? "" : path;
        Set<String> peerRoles = rolesOf(clientFingerprint);
        if (peerRoles.isEmpty()) {
            return false;
        }
        // The health probe is how the manager, the gateway and the runtime watch the Pod; everything else
        // carries data and comes from the gateway only.
        if (HEALTH_PATH.equals(normalized)) {
            return true;
        }
        return peerRoles.contains("gateway");
    }

    private Set<String> rolesOf(String fingerprint) {
        Set<String> roles = byFingerprint.get(fingerprint.toLowerCase(Locale.ROOT));
        return roles == null ? Set.of() : roles;
    }

    /**
     * The peers inverted: a certificate fingerprint to the roles it belongs to.
     *
     * @param peers the roles with their certificate fingerprints
     * @return the peers inverted, a certificate fingerprint to the roles it belongs to
     */
    private static Map<String, Set<String>> invert(Map<String, Set<String>> peers) {
        Map<String, Set<String>> byFingerprint = new java.util.LinkedHashMap<>();
        peers.forEach((role, fingerprints) -> fingerprints.forEach(fingerprint ->
                byFingerprint.computeIfAbsent(fingerprint, ignored -> new java.util.LinkedHashSet<>()).add(role)));
        Map<String, Set<String>> frozen = new java.util.LinkedHashMap<>();
        byFingerprint.forEach((fingerprint, roles) -> frozen.put(fingerprint, Set.copyOf(roles)));
        return Map.copyOf(frozen);
    }

    private static Mode modeOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.OFF;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "off" -> Mode.OFF;
            case "observe" -> Mode.OBSERVE;
            case "enforce" -> Mode.ENFORCE;
            default -> {
                LOG.warn("[link-mtls] unknown mode {}; the link stays off", raw);
                yield Mode.OFF;
            }
        };
    }

    /**
     * The {@code peers} object: a role per entry, its certificate fingerprints as the value.
     *
     * @param raw the {@code peers} object of the configuration
     * @return a role per entry with its certificate fingerprints as the value
     */
    private static Map<String, Set<String>> peers(Object raw) {
        Map<String, Set<String>> peers = new LinkedHashMap<>();
        if (!(raw instanceof Map<?, ?> values)) {
            return peers;
        }
        values.forEach((key, value) -> {
            String role = text(key);
            if (!ROLES.contains(role) || !(value instanceof List<?> fingerprints)) {
                return;
            }
            java.util.LinkedHashSet<String> known = new java.util.LinkedHashSet<>();
            fingerprints.forEach(fingerprint -> {
                String normalized = text(fingerprint).toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty()) {
                    known.add(normalized);
                }
            });
            if (!known.isEmpty()) {
                peers.put(role, Set.copyOf(known));
            }
        });
        return peers;
    }

    private static Path file(String value) {
        return value == null || value.isBlank() ? null : Path.of(value.strip());
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
