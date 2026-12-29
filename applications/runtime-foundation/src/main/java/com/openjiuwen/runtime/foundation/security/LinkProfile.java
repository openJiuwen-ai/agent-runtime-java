/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Port of foundation/security/link_profile.py {@code LinkProfile}.
 *
 * <p>Deployment-owned link identity loaded from a trusted local {@code profile.json}. The logical
 * path is kept so Kubernetes AtomicWriter/symlink swaps remain visible: revocation, peer-trust
 * updates and binding changes are re-checked on every call to {@link #current()}, while TLS
 * material must stay byte-identical to the startup snapshot (a change requires a restart).
 *
 * <p>Instances are immutable; equality covers the same fields as the frozen Python dataclass.
 *
 * @since 2026-12-18
 */
public final class LinkProfile {
    private static final List<String> TLS_NAMES = List.of("ca_file", "cert_file", "key_file");
    private static final Pattern PIN = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> HEALTH_PATHS = Set.of("/healthz", "/api/health", "/api/v1/health",
            "/api/v1/ready");
    private static final Set<String> RUNTIME_GATEWAY_PATHS = Set.of("/api/session/route", "/api/session/rebind",
            "/api/session/touch", "/api/session/cleanup", "/api/session/config_refresh");

    private final Path path;
    private final String mtlsDeploymentId;
    private final String mtlsBindingId;
    private final int mtlsBindingEpoch;
    private final String role;
    private final String caFile;
    private final String certFile;
    private final String keyFile;
    private final List<String> materialReferences;
    private final List<String> materialDigests;
    private final Function<String, String> env;

    private LinkProfile(Identity identity, List<String> paths, List<String> references, List<String> digests,
            Function<String, String> env) {
        this.path = identity.path;
        this.mtlsDeploymentId = identity.deploymentId;
        this.mtlsBindingId = identity.bindingId;
        this.mtlsBindingEpoch = identity.epoch;
        this.role = identity.role;
        this.caFile = paths.get(0);
        this.certFile = paths.get(1);
        this.keyFile = paths.get(2);
        this.materialReferences = List.copyOf(references);
        this.materialDigests = List.copyOf(digests);
        this.env = env;
    }

    /**
     * Loads a profile accepting any role.
     *
     * @param path profile path
     * @return profile
     * @throws LinkProfileError when the profile is invalid
     */
    public static LinkProfile load(String path) {
        return load(path, null, System::getenv);
    }

    /**
     * Loads a profile whose role must be one of {@code roles}.
     *
     * @param path profile path
     * @param roles accepted roles, or {@code null} for any role
     * @return profile
     * @throws LinkProfileError when the profile is invalid
     */
    public static LinkProfile load(String path, Set<String> roles) {
        return load(path, roles, System::getenv);
    }

    /**
     * Loads a profile with an explicit environment lookup.
     *
     * <p>Keeps the logical path so AtomicWriter/symlink swaps remain visible; TLS sockets still
     * use a coherent immutable startup snapshot.
     *
     * @param path profile path
     * @param roles accepted roles, or {@code null} for any role
     * @param env environment lookup ({@code os.getenv})
     * @return profile
     * @throws LinkProfileError when the profile is invalid
     */
    public static LinkProfile load(String path, Set<String> roles, Function<String, String> env) {
        Path source = expandUser(path).toAbsolutePath();
        Path snapshot = PyCompat.resolve(source);
        Map<String, Object> data = read(snapshot);
        Object role = data.get("role");
        if (!(role instanceof String) || !LinkProfileModule.ROLES.contains(role)
                || (roles != null && !roles.contains(role))) {
            throw new LinkProfileError("profile role does not match this component");
        }
        Object tlsValue = PyCompat.get(data, "tls", Collections.emptyMap());
        Map<?, ?> tls = tlsValue instanceof Map ? (Map<?, ?>) tlsValue : Collections.emptyMap();
        Object deploymentId = data.get("mtls_deployment_id");
        Object bindingId = data.get("mtls_binding_id");
        for (Object value : new Object[] {deploymentId, bindingId}) {
            if (!(value instanceof String) || PyCompat.strip((String) value).isEmpty()) {
                throw new LinkProfileError("profile requires mtls_deployment_id and mtls_binding_id");
            }
        }
        Object epoch = data.get("mtls_binding_epoch");
        if (!PyCompat.isInt(epoch) || ((Number) epoch).doubleValue() < 1
                || ((Number) epoch).doubleValue() > Integer.MAX_VALUE) {
            throw new LinkProfileError("profile mtls_binding_epoch must be a positive integer");
        }
        List<String> paths = new ArrayList<>();
        for (String name : TLS_NAMES) {
            paths.add(material(snapshot, tls, name));
        }
        List<String> references = new ArrayList<>();
        Map<String, Object> rawTls = PyCompat.asMap(data.get("tls"));
        for (String name : TLS_NAMES) {
            references.add((String) rawTls.get(name));
        }
        Identity identity = new Identity(source, (String) deploymentId, (String) bindingId,
                ((Number) epoch).intValue(), (String) role);
        LinkProfile profile = new LinkProfile(identity, paths, references, digests(paths), env);
        String[][] overrides = {
            {"CA_FILE", profile.caFile}, {"CERT_FILE", profile.certFile}, {"KEY_FILE", profile.keyFile},
        };
        for (String[] override : overrides) {
            String envName = "JIUWENSWARM_LINK_MTLS_" + override[0];
            String value = PyCompat.env(env, envName);
            if (!value.isEmpty() && !PyCompat.resolve(expandUser(value)).toString().equals(override[1])) {
                throw new LinkProfileError(envName + " conflicts with the deployment profile");
            }
        }
        profile.current();
        profile.sslContext();
        return profile;
    }

    private static String material(Path snapshot, Map<?, ?> tls, String name) {
        Object raw = tls.get(name);
        if (!(raw instanceof String) || ((String) raw).isEmpty()) {
            throw new LinkProfileError("profile tls." + name + " is required");
        }
        Path result = PyCompat.resolve(parentOf(snapshot).resolve((String) raw));
        if (!PyCompat.isFile(result)) {
            throw new LinkProfileError("profile tls." + name + " file is missing");
        }
        return result.toString();
    }

    private static Path parentOf(Path path) {
        Path parent = path.getParent();
        return parent != null ? parent : path;
    }

    private static Path expandUser(String value) {
        if ("~".equals(value)) {
            return Paths.get(System.getProperty("user.home"));
        }
        if (value.startsWith("~/")) {
            return Paths.get(System.getProperty("user.home"), value.substring(2));
        }
        return Paths.get(value);
    }

    /**
     * Resolves the TLS material of one profile generation (Python {@code _material_snapshot}).
     *
     * <p>Relative TLS paths must come from the same generation, not a second read of Kubernetes
     * {@code ..data}.
     *
     * @param source resolved profile path
     * @param data parsed profile
     * @return resolved CA, certificate and key paths
     */
    private static List<String> materialSnapshot(Path source, Map<String, Object> data) {
        Map<String, Object> tls = PyCompat.asMap(data.get("tls"));
        List<String> out = new ArrayList<>();
        for (String name : TLS_NAMES) {
            out.add(PyCompat.resolve(parentOf(source).resolve((String) tls.get(name))).toString());
        }
        return out;
    }

    private static List<String> digests(List<String> paths) {
        List<String> out = new ArrayList<>();
        try {
            for (String file : paths) {
                out.add(LinkProfileModule.sha256Hex(Files.readAllBytes(Paths.get(file))));
            }
        } catch (IOException exc) {
            throw new LinkProfileError("link TLS material cannot be read", exc);
        }
        return out;
    }

    /**
     * Reads and validates a profile document (Python {@code _read}).
     *
     * @param path resolved profile path
     * @return parsed profile
     * @throws LinkProfileError when the document is unreadable or invalid
     */
    static Map<String, Object> read(Path path) {
        Object parsed;
        try {
            parsed = PyCompat.loads(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException exc) {
            throw new LinkProfileError("link profile cannot be read", exc);
        }
        if (!(parsed instanceof Map) || !PyCompat.eq(((Map<?, ?>) parsed).get("version"), 1)) {
            throw new LinkProfileError("unsupported link profile version");
        }
        Map<String, Object> data = PyCompat.asMap(parsed);
        if (!"active".equals(data.get("status"))) {
            throw new LinkProfileError("link binding is not active");
        }
        if (!(data.get("role") instanceof String) || !LinkProfileModule.ROLES.contains(data.get("role"))) {
            throw new LinkProfileError("invalid local role");
        }
        Object tls = data.get("tls");
        if (!(tls instanceof Map) || !hasTlsReferences((Map<?, ?>) tls)) {
            throw new LinkProfileError("profile requires TLS file references");
        }
        Object peers = data.get("peers");
        if (!(peers instanceof Map) || ((Map<?, ?>) peers).isEmpty()) {
            throw new LinkProfileError("profile requires pinned peer certificates");
        }
        validatePins((Map<?, ?>) peers);
        Object endpoints = PyCompat.get(data, "endpoints", Collections.emptyMap());
        if (!(endpoints instanceof Map)) {
            throw new LinkProfileError("invalid managed endpoints");
        }
        for (Object key : ((Map<?, ?>) endpoints).keySet()) {
            if (!LinkProfileModule.ROLES.contains(key)) {
                throw new LinkProfileError("invalid managed endpoints");
            }
        }
        for (Object authority : ((Map<?, ?>) endpoints).values()) {
            LinkProfileModule.authority(authority);
        }
        return data;
    }

    private static boolean hasTlsReferences(Map<?, ?> tls) {
        for (String name : TLS_NAMES) {
            Object value = tls.get(name);
            if (!(value instanceof String) || ((String) value).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static void validatePins(Map<?, ?> peers) {
        List<Object> allPins = new ArrayList<>();
        for (Map.Entry<?, ?> entry : peers.entrySet()) {
            Object pins = entry.getValue();
            if (!LinkProfileModule.ROLES.contains(entry.getKey()) || !(pins instanceof List)
                    || ((List<?>) pins).isEmpty()) {
                throw new LinkProfileError("invalid peer role or pin list");
            }
            for (Object pin : (List<?>) pins) {
                if (!(pin instanceof String) || !PIN.matcher((String) pin).matches()) {
                    throw new LinkProfileError("peer pins must be SHA-256 DER fingerprints");
                }
            }
            allPins.addAll((List<?>) pins);
        }
        if (new HashSet<>(allPins).size() != allPins.size()) {
            throw new LinkProfileError("a certificate cannot represent multiple peer roles");
        }
    }

    /**
     * Rechecks revocation on every request, including pooled TLS connections.
     *
     * @return the current, validated profile document
     * @throws LinkProfileError when the binding was revoked, changed or its material differs
     */
    public Map<String, Object> current() {
        return currentSnapshot().data;
    }

    private Snapshot currentSnapshot() {
        Path snapshot = PyCompat.resolve(path);
        Map<String, Object> data = read(snapshot);
        if (!(Objects.equals(data.get("mtls_deployment_id"), mtlsDeploymentId)
                && Objects.equals(data.get("mtls_binding_id"), mtlsBindingId)
                && PyCompat.eq(data.get("mtls_binding_epoch"), mtlsBindingEpoch)
                && Objects.equals(data.get("role"), role))) {
            throw new LinkProfileError("binding changed; restart with the new identity");
        }
        Map<String, Object> tls = PyCompat.asMap(data.get("tls"));
        List<Object> references = new ArrayList<>();
        for (String name : TLS_NAMES) {
            references.add(tls.get(name));
        }
        if (!references.equals(materialReferences)) {
            throw new LinkProfileError("TLS material reference changed; restart with the new identity");
        }
        List<String> paths = materialSnapshot(snapshot, data);
        if (!digests(paths).equals(materialDigests)) {
            throw new LinkProfileError("TLS material changed; restart with the new identity");
        }
        Object pins = PyCompat.get(PyCompat.asMap(data.get("peers")), role, Collections.emptyList());
        if (!((List<?>) pins).contains(LinkProfileModule.certFingerprint(paths.get(1)))) {
            throw new LinkProfileError("local certificate is not pinned for this role");
        }
        return new Snapshot(data, paths);
    }

    /**
     * Client TLS context ({@code ssl.create_default_context(cafile=...)} + {@code load_cert_chain}).
     * Combine with {@link TlsMaterial#clientParameters()} semantics: TLS 1.2+ and hostname checks.
     *
     * @return TLS context trusting the profile CA and presenting the profile certificate
     */
    public SSLContext sslContext() {
        return sslContext(null);
    }

    /**
     * Client TLS context with an optional CA override.
     *
     * @param caFileOverride CA bundle to trust instead of the profile CA, or {@code null}
     * @return TLS context
     * @throws LinkProfileError when the material cannot be loaded
     */
    public SSLContext sslContext(String caFileOverride) {
        return sslContext(caFileOverride, UnaryOperator.identity());
    }

    /**
     * Client TLS context whose trust manager is wrapped (used by {@link PinnedAsyncTransport}).
     *
     * @param caFileOverride CA bundle override, or {@code null}
     * @param wrap wraps the PKIX trust manager built from the current CA file
     * @return TLS context built from the current profile generation
     */
    SSLContext sslContext(String caFileOverride, UnaryOperator<X509ExtendedTrustManager> wrap) {
        List<String> paths = currentSnapshot().paths;
        String trust = caFileOverride != null && !caFileOverride.isEmpty() ? caFileOverride : paths.get(0);
        try {
            return TlsMaterial.context(Paths.get(paths.get(1)), Paths.get(paths.get(2)),
                    wrap.apply(TlsMaterial.trustManager(Paths.get(trust))));
        } catch (IOException | GeneralSecurityException exc) {
            throw new LinkProfileError("link TLS material cannot be loaded", exc);
        }
    }

    /**
     * Server TLS context for Java servers (the Python server receives the file paths through
     * {@link #serverKwargs()}). Servers must require client certificates, see
     * {@link #serverSslParameters()}.
     *
     * @return TLS context trusting the profile CA for client certificates
     */
    public SSLContext serverSslContext() {
        return sslContext(null);
    }

    /**
     * Server-side TLS parameters ({@code ssl_cert_reqs=CERT_REQUIRED}, TLS 1.2+).
     *
     * @return SSL parameters
     */
    public static javax.net.ssl.SSLParameters serverSslParameters() {
        return TlsMaterial.serverParameters();
    }

    /**
     * Client-side TLS parameters (TLS 1.2+, HTTPS hostname verification).
     *
     * @return SSL parameters
     */
    public static javax.net.ssl.SSLParameters clientSslParameters() {
        return TlsMaterial.clientParameters();
    }

    /**
     * Binding headers after a revocation re-check.
     *
     * @return binding id and epoch headers
     */
    public Map<String, String> headers() {
        current();
        Map<String, String> out = new LinkedHashMap<>();
        out.put("X-Jiuwenswarm-Mtls-Binding-Id", mtlsBindingId);
        out.put("X-Jiuwenswarm-Mtls-Binding-Epoch", String.valueOf(mtlsBindingEpoch));
        return out;
    }

    /**
     * Verifies an authenticated TLS peer certificate against the pinned roles.
     *
     * @param der DER of the peer certificate, may be {@code null}
     * @param allowedRoles roles the peer may hold
     * @return the matched role
     * @throws LinkProfileError when the peer is not authorized
     */
    public String verifyPeer(byte[] der, Set<String> allowedRoles) {
        return verifyPeer(der, allowedRoles, null);
    }

    /**
     * Verifies an authenticated TLS peer certificate.
     *
     * @param der DER of the peer certificate, may be {@code null}
     * @param allowedRoles roles the peer may hold
     * @param expectedFingerprints instance-binding pins that override the profile role pins, or {@code null}
     * @return the matched role (the first allowed role when instance pins are used)
     * @throws LinkProfileError when the peer is not authorized
     */
    public String verifyPeer(byte[] der, Set<String> allowedRoles, Set<String> expectedFingerprints) {
        Map<String, Object> data = current();
        if (der == null || der.length == 0) {
            throw new LinkProfileError("authenticated TLS peer certificate is missing");
        }
        try {
            LinkProfileModule.checkValidity(TlsMaterial.loadDerCertificate(der));
        } catch (CertificateException exc) {
            throw new LinkProfileError("authenticated TLS peer certificate cannot be parsed", exc);
        }
        String pin = LinkProfileModule.fingerprint(der);
        if (expectedFingerprints != null) {
            if (!expectedFingerprints.contains(pin)) {
                throw new LinkProfileError("peer certificate is not authorized for this instance binding");
            }
            return allowedRoles.iterator().next();
        }
        Map<String, Object> peers = PyCompat.asMap(data.get("peers"));
        for (String allowed : allowedRoles) {
            Object pins = PyCompat.get(peers, allowed, Collections.emptyList());
            if (((List<?>) pins).contains(pin)) {
                return allowed;
            }
        }
        throw new LinkProfileError("peer certificate is not authorized for this binding and role");
    }

    /**
     * Authorizes a data-plane request with default options (headers required, gateway peer = manager).
     *
     * @param scope request scope: {@code path} and {@link LinkProfileModule#PEER_CERT_SCOPE}
     * @param headers request headers
     * @throws LinkProfileError when the request is not authorized
     */
    public void authorize(Map<String, Object> scope, Map<String, String> headers) {
        authorize(scope, headers, true, "manager");
    }

    /**
     * Authorizes a data-plane request by authenticated peer role and binding headers.
     *
     * @param scope request scope: {@code path} and {@link LinkProfileModule#PEER_CERT_SCOPE} (DER bytes)
     * @param headers request headers (case-insensitive)
     * @param headerRequired whether the binding headers must match on non-health paths
     * @param gatewayPeerRole the role allowed to call a gateway
     * @throws LinkProfileError when the request is not authorized
     */
    public void authorize(Map<String, Object> scope, Map<String, String> headers, boolean headerRequired,
            String gatewayPeerRole) {
        Object pathValue = PyCompat.get(scope, "path", "");
        boolean health = HEALTH_PATHS.contains(pathValue);
        Set<String> allowed = new java.util.LinkedHashSet<>();
        if (health) {
            allowed.addAll(List.of("manager", "gateway", "runtime"));
            if ("gateway".equals(role)) {
                allowed.add("web-server");
            }
        } else if ("gateway".equals(role)) {
            allowed.add(gatewayPeerRole);
        } else if ("runtime".equals(role)) {
            allowed.add(RUNTIME_GATEWAY_PATHS.contains(pathValue) ? "gateway" : "manager");
        } else if ("agentserver".equals(role)) {
            allowed.add("gateway");
        } else {
            throw new LinkProfileError("manager profiles cannot serve data-plane APIs");
        }
        Object peer = scope.get(LinkProfileModule.PEER_CERT_SCOPE);
        verifyPeer(peer instanceof byte[] ? (byte[]) peer : null, allowed);
        if (headerRequired && !health) {
            Map<String, String> normalized = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                normalized.put(String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT), entry.getValue());
            }
            if (!Objects.equals(normalized.get("x-jiuwenswarm-mtls-binding-id"), mtlsBindingId)
                    || !Objects.equals(normalized.get("x-jiuwenswarm-mtls-binding-epoch"),
                    String.valueOf(mtlsBindingEpoch))) {
                throw new LinkProfileError("request binding does not match authenticated deployment");
            }
        }
    }

    /**
     * Endpoint resolution in enforce mode.
     *
     * @param value bare authority, URL or {@code link://role/path}
     * @param targetRole role of the target service
     * @return resolved URL
     */
    public String endpoint(String value, String targetRole) {
        return endpoint(value, targetRole, true);
    }

    /**
     * Upgrades declared services and their same-namespace Kubernetes DNS names.
     *
     * <p>Explicit external HTTP URLs are NOT silently upgraded. Ports, paths and query strings are
     * preserved; credentials and fragments are forbidden.
     *
     * @param value bare authority, URL or {@code link://role/path}
     * @param targetRole role of the target service
     * @param enforced whether mTLS is enforced (HTTPS) or observed (HTTP)
     * @return resolved URL
     * @throws LinkProfileError when the endpoint is ambiguous, plaintext-external or malformed
     */
    public String endpoint(String value, String targetRole, boolean enforced) {
        Map<String, Object> data = current();
        Object authority = PyCompat.asMap(PyCompat.get(data, "endpoints", Collections.emptyMap())).get(targetRole);
        Set<String> managed = LinkProfileModule.managedAuthorities(authority, env);
        String text = PyCompat.strip(value);
        if (!text.contains("://")) {
            String bare = LinkProfileModule.authority(text);
            if (!managed.contains(bare)) {
                throw new LinkProfileError("bare endpoint must match the declared managed authority");
            }
            return (enforced ? "https://" : "http://") + bare;
        }
        UrlSplit parsed = UrlSplit.split(text);
        if (PyCompat.truthy(parsed.username().orElse("")) || PyCompat.truthy(parsed.password().orElse(""))
                || !parsed.fragment().isEmpty()) {
            throw new LinkProfileError("endpoint credentials and fragments are forbidden");
        }
        if ("link".equals(parsed.scheme())) {
            if (!parsed.netloc().equals(targetRole) || !PyCompat.truthy(authority)) {
                throw new LinkProfileError("managed endpoint " + targetRole + " is not configured");
            }
            return UrlSplit.unsplit(enforced ? "https" : "http", (String) authority, parsed.path(), parsed.query(),
                    "");
        }
        if (!("http".equals(parsed.scheme()) || "https".equals(parsed.scheme())) || parsed.hostname().isEmpty()) {
            throw new LinkProfileError("endpoint must be HTTP(S) or link://role");
        }
        if (managed.contains(parsed.netloc().toLowerCase(Locale.ROOT))) {
            return UrlSplit.unsplit(enforced ? "https" : parsed.scheme(), parsed.netloc(), parsed.path(),
                    parsed.query(), "");
        }
        if (enforced && !"https".equals(parsed.scheme())) {
            throw new LinkProfileError("external endpoint must explicitly use https:// in enforce mode");
        }
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * Returns the declared authority first, followed by its local DNS aliases.
     *
     * @param targetRole role
     * @return authorities, empty when the role has no declared endpoint
     */
    public List<String> managedAuthorities(String targetRole) {
        Object authority = PyCompat.asMap(PyCompat.get(current(), "endpoints", Collections.emptyMap()))
                .get(targetRole);
        List<String> out = new ArrayList<>();
        if (!PyCompat.truthy(authority)) {
            return out;
        }
        String canonical = LinkProfileModule.authority(authority);
        out.add(canonical);
        Set<String> others = new TreeSet<>(LinkProfileModule.managedAuthorities(authority, env));
        others.remove(canonical);
        out.addAll(others);
        return out;
    }

    /**
     * Server options mirroring the uvicorn keyword arguments of the Python implementation.
     *
     * @return map with {@code http}, {@code ws}, {@code ssl_ca_certs}, {@code ssl_certfile},
     *     {@code ssl_keyfile} and {@code ssl_cert_reqs}
     */
    public Map<String, Object> serverKwargs() {
        List<String> paths = currentSnapshot().paths;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("http", PeerCertificateH11Protocol.class);
        out.put("ws", "none");
        out.put("ssl_ca_certs", paths.get(0));
        out.put("ssl_certfile", paths.get(1));
        out.put("ssl_keyfile", paths.get(2));
        out.put("ssl_cert_reqs", "CERT_REQUIRED");
        return out;
    }

    /**
     * Client options: a pinned transport for {@code role}.
     *
     * @param targetRole role of the server
     * @return map with the {@code transport} entry
     */
    public Map<String, Object> clientKwargs(String targetRole) {
        return clientKwargs(targetRole, null, null);
    }

    /**
     * Client options: a pinned transport for {@code role}.
     *
     * @param targetRole role of the server
     * @param expectedFingerprints instance-binding pins, or {@code null}
     * @param caFileOverride CA bundle override, or {@code null}
     * @return map with the {@code transport} entry
     */
    public Map<String, Object> clientKwargs(String targetRole, Set<String> expectedFingerprints,
            String caFileOverride) {
        current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transport", new PinnedAsyncTransport(this, targetRole, expectedFingerprints, caFileOverride));
        return out;
    }

    /**
     * Typed variant of {@link #clientKwargs(String, Set, String)}.
     *
     * @param targetRole role of the server
     * @param expectedFingerprints instance-binding pins, or {@code null}
     * @param caFileOverride CA bundle override, or {@code null}
     * @return pinned transport
     */
    public PinnedAsyncTransport clientTransport(String targetRole, Set<String> expectedFingerprints,
            String caFileOverride) {
        return (PinnedAsyncTransport) clientKwargs(targetRole, expectedFingerprints, caFileOverride).get("transport");
    }

    /**
     * Logical profile path (not resolved).
     *
     * @return path
     */
    public Path path() {
        return path;
    }

    /**
     * Deployment id.
     *
     * @return mtls_deployment_id
     */
    public String mtlsDeploymentId() {
        return mtlsDeploymentId;
    }

    /**
     * Binding id.
     *
     * @return mtls_binding_id
     */
    public String mtlsBindingId() {
        return mtlsBindingId;
    }

    /**
     * Binding epoch.
     *
     * @return mtls_binding_epoch
     */
    public int mtlsBindingEpoch() {
        return mtlsBindingEpoch;
    }

    /**
     * Local role.
     *
     * @return role
     */
    public String role() {
        return role;
    }

    /**
     * Resolved CA file at load time.
     *
     * @return CA path
     */
    public String caFile() {
        return caFile;
    }

    /**
     * Resolved certificate file at load time.
     *
     * @return certificate path
     */
    public String certFile() {
        return certFile;
    }

    /**
     * Resolved key file at load time.
     *
     * @return key path
     */
    public String keyFile() {
        return keyFile;
    }

    /**
     * Raw TLS references from the profile.
     *
     * @return ca_file, cert_file, key_file references
     */
    public List<String> materialReferences() {
        return materialReferences;
    }

    /**
     * SHA-256 digests of the TLS material at load time.
     *
     * @return digests in ca, cert, key order
     */
    public List<String> materialDigests() {
        return materialDigests;
    }

    /**
     * Deployment identity of this profile.
     *
     * @return identity record
     */
    public MTLSDeploymentIdentity identity() {
        return new MTLSDeploymentIdentity(mtlsDeploymentId, mtlsBindingId, mtlsBindingEpoch);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LinkProfile)) {
            return false;
        }
        LinkProfile that = (LinkProfile) other;
        return mtlsBindingEpoch == that.mtlsBindingEpoch && path.equals(that.path)
                && mtlsDeploymentId.equals(that.mtlsDeploymentId) && mtlsBindingId.equals(that.mtlsBindingId)
                && role.equals(that.role) && caFile.equals(that.caFile) && certFile.equals(that.certFile)
                && keyFile.equals(that.keyFile) && materialReferences.equals(that.materialReferences)
                && materialDigests.equals(that.materialDigests);
    }

    @Override
    public int hashCode() {
        return Objects.hash(path, mtlsDeploymentId, mtlsBindingId, mtlsBindingEpoch, role, caFile, certFile,
                keyFile, materialReferences, materialDigests);
    }

    @Override
    public String toString() {
        return "LinkProfile(path=" + path + ", mtls_deployment_id=" + mtlsDeploymentId + ", mtls_binding_id="
                + mtlsBindingId + ", mtls_binding_epoch=" + mtlsBindingEpoch + ", role=" + role + ")";
    }

    /** Identity fields used by the constructor (keeps the constructor short). */
    private static final class Identity {
        private final Path path;
        private final String deploymentId;
        private final String bindingId;
        private final int epoch;
        private final String role;

        Identity(Path path, String deploymentId, String bindingId, int epoch, String role) {
            this.path = path;
            this.deploymentId = deploymentId;
            this.bindingId = bindingId;
            this.epoch = epoch;
            this.role = role;
        }
    }

    /** One coherent profile generation: parsed document plus resolved TLS paths. */
    private static final class Snapshot {
        private final Map<String, Object> data;
        private final List<String> paths;

        Snapshot(Map<String, Object> data, List<String> paths) {
            this.data = data;
            this.paths = paths;
        }
    }
}
