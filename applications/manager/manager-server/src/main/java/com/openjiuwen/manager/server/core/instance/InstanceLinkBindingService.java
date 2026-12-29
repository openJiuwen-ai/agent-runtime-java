/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.manager.server.schemas.LinkBindingCreateBody;
import com.openjiuwen.manager.server.schemas.LinkBindingView;
import com.openjiuwen.manager.server.security.ManagerLinkMTLSConfig;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/instance/link_binding_service.py.
 *
 * <p>Orchestrates the Gateway to Runtime link binding of an instance. Python {@code LookupError} maps to
 * {@link NoSuchElementException}; {@link LinkBindingConflict} is the Python {@code ValueError} subclass of the same
 * name. It is a Spring bean over the application {@link DbHandler}; callers holding another handler (Python
 * {@code InstanceLinkBindingService(handler)}) construct it directly.
 *
 * @since 2026-12-18
 */
@Component
public class InstanceLinkBindingService {
    private static final String TABLE = LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF.tableName();

    private static final String INSTANCE_TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();

    private static final String PROTOCOL_VERSION = "0.0.1";

    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    private static final Pattern IPV_FUTURE = Pattern.compile("^v[a-fA-F0-9]+\\..+$", Pattern.DOTALL);

    private static final int MAX_PORT = 65535;

    private final DbHandler handler;

    private final Clock clock;

    /**
     * Creates the service with the system UTC clock.
     *
     * @param handler database handler
     */
    @Autowired
    public InstanceLinkBindingService(DbHandler handler) {
        this(handler, Clock.systemUTC());
    }

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param clock clock used for {@code bound_at} / {@code updated_at}
     */
    public InstanceLinkBindingService(DbHandler handler, Clock clock) {
        this.handler = handler;
        this.clock = clock;
    }

    /**
     * Reads the link binding of an instance.
     *
     * @param clusterId instance id
     * @return the binding view, or empty
     */
    public Optional<LinkBindingView> get(String clusterId) {
        return handler.get(TABLE, Map.of("cluster_id", clusterId)).map(InstanceLinkBindingService::view);
    }

    /**
     * Binds the instance, loading the deployment profile from the environment.
     *
     * @param clusterId instance id
     * @param body binding request
     * @return the active binding
     */
    public LinkBindingView bind(String clusterId, LinkBindingCreateBody body) {
        return bind(clusterId, body, null);
    }

    /**
     * Creates (or idempotently confirms) the active link binding of an instance.
     *
     * @param clusterId instance id
     * @param body binding request
     * @param profile installed deployment profile, or null to load it from the environment
     * @return the active binding
     * @throws NoSuchElementException when the instance does not exist
     * @throws LinkBindingConflict when the request conflicts with existing bindings
     */
    public LinkBindingView bind(String clusterId, LinkBindingCreateBody body, LinkProfile profile) {
        Map<String, Object> instance = handler.get(INSTANCE_TABLE, Map.of("cluster_id", clusterId))
                .orElseThrow(() -> new NoSuchElementException("instance not found"));

        List<String> gatewayAliases;
        List<String> runtimeAliases;
        try {
            LinkProfile effective = profile;
            if (effective == null) {
                effective = ManagerLinkMTLSConfig.fromEnv().profile();
            }
            gatewayAliases = effective != null ? effective.managedAuthorities("gateway") : List.of();
            runtimeAliases = effective != null ? effective.managedAuthorities("runtime") : List.of();
        } catch (LinkProfileError exc) {
            throw new LinkBindingConflict("cannot load the installed deployment profile", exc);
        }

        Map.Entry<String, List<String>> gateway = matchingInstanceEndpoint(instance, "gateway_host",
                body.mtlsGatewayEndpoint(), gatewayAliases);
        Map.Entry<String, List<String>> runtime = matchingInstanceEndpoint(instance, "runtime_host",
                body.mtlsRuntimeEndpoint(), runtimeAliases);
        List<String> gatewayAuthorities = gateway.getValue();
        List<String> runtimeAuthorities = runtime.getValue();

        Optional<Map<String, Object>> current = handler.get(TABLE, Map.of("cluster_id", clusterId));
        if (current.isPresent() && "bound".equals(current.get().get("status"))) {
            if (sameActiveBinding(current.get(), body, gatewayAuthorities, runtimeAuthorities)) {
                return view(current.get());
            }
            throw new LinkBindingConflict("instance already has an active link binding");
        }

        assertEndpointAvailable("mtls_gateway_active_key", gatewayAuthorities, clusterId);
        assertEndpointAvailable("mtls_runtime_active_key", runtimeAuthorities, clusterId);

        OffsetDateTime now = Utils.utcNow(clock);
        long previousEpoch = current.map(row -> toLong(row.get("mtls_binding_epoch"))).orElse(0L);
        long requestedEpoch = body.mtlsBindingEpoch();
        if (current.isPresent() && requestedEpoch <= previousEpoch) {
            throw new LinkBindingConflict("new binding epoch must be greater than the previous binding epoch");
        }
        Map<String, Object> data = body.data() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(body.data());
        data.put("manager_cert_fingerprint", body.managerCertFingerprint());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mtls_binding_id", body.mtlsBindingId().strip());
        payload.put("mtls_binding_epoch", body.mtlsBindingEpoch());
        payload.put("protocol_version", PROTOCOL_VERSION);
        payload.put("mtls_gateway_endpoint", gateway.getKey());
        payload.put("mtls_runtime_endpoint", runtime.getKey());
        payload.put("mtls_gateway_active_key", gatewayAuthorities.get(0));
        payload.put("mtls_runtime_active_key", runtimeAuthorities.get(0));
        payload.put("gateway_cert_fingerprint", body.gatewayCertFingerprint().strip());
        payload.put("runtime_cert_fingerprint", body.runtimeCertFingerprint().strip());
        payload.put("agentserver_cert_fingerprint", body.agentserverCertFingerprint().strip());
        payload.put("trust_bundle_ref", body.trustBundleRef().strip());
        payload.put("status", "bound");
        payload.put("bound_at", now);
        payload.put("unbound_at", null);
        payload.put("updated_at", now);
        payload.put("updated_by", body.updatedBy().strip());
        payload.put("data", data);

        Optional<Map<String, Object>> row;
        try {
            if (current.isEmpty()) {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("cluster_id", clusterId);
                values.put("created_at", now);
                values.putAll(payload);
                row = Optional.ofNullable(handler.create(TABLE, values));
            } else {
                Map<String, Object> filters = new LinkedHashMap<>();
                filters.put("cluster_id", clusterId);
                filters.put("status", current.get().get("status"));
                filters.put("mtls_binding_epoch", previousEpoch);
                row = handler.update(TABLE, filters, payload);
            }
        } catch (RuntimeException exc) {
            if (isIntegrityError(exc)) {
                throw new LinkBindingConflict("gateway or runtime is already actively bound", exc);
            }
            throw exc;
        }
        return view(row.orElseThrow(() -> new LinkBindingConflict("link binding changed concurrently; retry")));
    }

    /**
     * Releases the active binding of an instance.
     *
     * @param clusterId instance id
     * @param updatedBy operator
     * @return the binding view and whether this call changed it
     * @throws NoSuchElementException when there is no binding
     * @throws LinkBindingConflict when the binding changed concurrently
     */
    public Map.Entry<LinkBindingView, Boolean> unbind(String clusterId, String updatedBy) {
        Map<String, Object> current = handler.get(TABLE, Map.of("cluster_id", clusterId))
                .orElseThrow(() -> new NoSuchElementException("link binding not found"));
        if (!"bound".equals(current.get("status"))) {
            return new AbstractMap.SimpleImmutableEntry<>(view(current), Boolean.FALSE);
        }

        OffsetDateTime now = Utils.utcNow(clock);
        long epoch = toLong(current.get("mtls_binding_epoch"));
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("status", "bound");
        filters.put("mtls_binding_epoch", epoch);
        Map<String, Object> values = new LinkedHashMap<>();
        // Bump the epoch and release the unique keys in the control plane first; the old identity only really
        // becomes invalid after the data plane rotates its Secret/trust bundle per the API's rotation_required
        // flag and restarts.
        values.put("mtls_binding_epoch", epoch + 1);
        values.put("mtls_gateway_active_key", null);
        values.put("mtls_runtime_active_key", null);
        values.put("status", "unbound");
        values.put("unbound_at", now);
        values.put("updated_at", now);
        String operator = updatedBy == null ? "" : updatedBy.strip();
        values.put("updated_by", operator.isEmpty() ? "system" : operator);
        Optional<Map<String, Object>> row = handler.update(TABLE, filters, values);
        if (row.isEmpty()) {
            Optional<Map<String, Object>> latest = handler.get(TABLE, Map.of("cluster_id", clusterId));
            if (latest.isPresent() && !"bound".equals(latest.get().get("status"))) {
                return new AbstractMap.SimpleImmutableEntry<>(view(latest.get()), Boolean.FALSE);
            }
            throw new LinkBindingConflict("link binding changed concurrently; retry");
        }
        return new AbstractMap.SimpleImmutableEntry<>(view(row.get()), Boolean.TRUE);
    }

    /**
     * Binds the co-deployed target without changing Manager's instance ID.
     *
     * <p>This is a narrow bootstrap path for an all-in-one deployment. It only adopts a profile when both instance
     * endpoints identify the Gateway and Runtime declared by that profile. Other instances use the explicit binding
     * API and retain their independent IDs/materials.
     *
     * @param clusterId instance id
     * @param profile installed deployment profile
     * @return the active binding
     * @throws NoSuchElementException when the instance does not exist
     * @throws LinkBindingConflict when the profile does not match or is incomplete
     */
    public LinkBindingView adoptDeploymentProfile(String clusterId, LinkProfile profile) {
        Map<String, Object> instance = handler.get(INSTANCE_TABLE, Map.of("cluster_id", clusterId))
                .orElseThrow(() -> new NoSuchElementException("instance not found"));
        Map<String, Object> profileData = profile.current();
        String gatewayEndpoint = profileInstanceEndpoint(instance, profile, "gateway");
        String runtimeEndpoint = profileInstanceEndpoint(instance, profile, "runtime");
        Object rawPeers = profileData.getOrDefault("peers", Collections.emptyMap());
        LinkBindingCreateBody body;
        try {
            Map<?, ?> peers = rawPeers instanceof Map ? (Map<?, ?>) rawPeers : Collections.emptyMap();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("binding_source", "deployment-profile");
            body = validatedCreateBody(new LinkBindingCreateBody(
                    profile.mtlsBindingId(),
                    (long) profile.mtlsBindingEpoch(),
                    gatewayEndpoint,
                    runtimeEndpoint,
                    LinkProfileModule.certFingerprint(profile.certFile()),
                    singlePin(peers, "gateway"),
                    singlePin(peers, "runtime"),
                    singlePin(peers, "agentserver"),
                    "profile://ca",
                    "deployment-profile",
                    data));
        } catch (IllegalArgumentException | ClassCastException exc) {
            throw new LinkBindingConflict("installed deployment profile is incomplete", exc);
        }
        return bind(clusterId, body, profile);
    }

    /**
     * Applies the pydantic normalisation and constraints of {@code LinkBindingCreateBody}: strips the text fields,
     * lower-cases the fingerprints and rejects values the model would reject (Python raises a validation error,
     * a {@code ValueError}).
     */
    private static LinkBindingCreateBody validatedCreateBody(LinkBindingCreateBody raw) {
        String bindingId = requiredText(raw.mtlsBindingId(), "mtls_binding_id", 64);
        if (raw.mtlsBindingEpoch() == null) {
            throw new IllegalArgumentException("mtls_binding_epoch is required");
        }
        long epoch = raw.mtlsBindingEpoch();
        if (epoch < 1 || epoch > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("mtls_binding_epoch out of range");
        }
        String gatewayEndpoint = requiredText(raw.mtlsGatewayEndpoint(), "mtls_gateway_endpoint", 128);
        String runtimeEndpoint = requiredText(raw.mtlsRuntimeEndpoint(), "mtls_runtime_endpoint", 128);
        String trustBundleRef = requiredText(raw.trustBundleRef(), "trust_bundle_ref", 512);
        String updatedBy = requiredText(raw.updatedBy(), "updated_by", 64);
        if (gatewayEndpoint.equals(runtimeEndpoint)) {
            throw new IllegalArgumentException("mtls_gateway_endpoint and mtls_runtime_endpoint must differ");
        }
        return new LinkBindingCreateBody(bindingId, epoch, gatewayEndpoint, runtimeEndpoint,
                fingerprint(raw.managerCertFingerprint(), "manager_cert_fingerprint"),
                fingerprint(raw.gatewayCertFingerprint(), "gateway_cert_fingerprint"),
                fingerprint(raw.runtimeCertFingerprint(), "runtime_cert_fingerprint"),
                fingerprint(raw.agentserverCertFingerprint(), "agentserver_cert_fingerprint"),
                trustBundleRef, updatedBy, raw.data());
    }

    private static String requiredText(String value, String field, int maxLength) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(field + ": value must not be blank");
        }
        if (text.length() > maxLength) {
            throw new IllegalArgumentException(field + ": too long");
        }
        return text;
    }

    private static String fingerprint(String value, String field) {
        String text = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (!SHA256_PATTERN.matcher(text).matches()) {
            throw new IllegalArgumentException(field + ": invalid fingerprint");
        }
        return text;
    }

    private static String profileInstanceEndpoint(Map<String, Object> instance, LinkProfile profile, String role) {
        String column = role + "_host";
        String configured = endpointAuthority(instance.get(column));
        if (!profile.managedAuthorities(role).contains(configured)) {
            throw new LinkBindingConflict(column + " does not match the installed deployment profile");
        }
        return configured;
    }

    private void assertEndpointAvailable(String activeKey, List<String> authorities, String clusterId) {
        // Older rows may use a qualified DNS name as their unique key.
        for (String authority : authorities) {
            Optional<Map<String, Object>> row = handler.get(TABLE, Map.of(activeKey, authority));
            if (row.isPresent() && !Objects.equals(row.get().get("cluster_id"), clusterId)) {
                String side = activeKey.endsWith("_active_key")
                        ? activeKey.substring(0, activeKey.length() - "_active_key".length())
                        : activeKey;
                throw new LinkBindingConflict(side + " is already actively bound");
            }
        }
    }

    private static Map.Entry<String, List<String>> matchingInstanceEndpoint(Map<String, Object> instance,
            String column, String supplied, List<String> aliases) {
        String configured = endpointAuthority(instance.get(column));
        String requested = endpointAuthority(supplied);
        if (requested.isEmpty()) {
            throw new LinkBindingConflict("invalid mTLS endpoint for " + column);
        }
        if (aliases.contains(configured) && aliases.contains(requested)) {
            return new AbstractMap.SimpleImmutableEntry<>(configured, aliases);
        }
        if (!configured.equals(requested)) {
            throw new LinkBindingConflict("mTLS endpoint does not match instance " + column);
        }
        return new AbstractMap.SimpleImmutableEntry<>(configured, List.of(configured));
    }

    private static LinkBindingView view(Map<String, Object> row) {
        Map<String, Object> data = asStringMap(row.get("data"));
        return new LinkBindingView(
                text(row.get("cluster_id")),
                text(row.get("mtls_binding_id")),
                toLong(row.get("mtls_binding_epoch")),
                text(row.get("protocol_version")),
                text(row.get("mtls_gateway_endpoint")),
                text(row.get("mtls_runtime_endpoint")),
                managerFingerprint(data),
                text(row.get("gateway_cert_fingerprint")),
                text(row.get("runtime_cert_fingerprint")),
                text(row.get("agentserver_cert_fingerprint")),
                text(row.get("trust_bundle_ref")),
                text(row.get("status")),
                Objects.requireNonNullElse(Utils.isoDatetime(row.get("bound_at")), ""),
                Utils.isoDatetime(row.get("unbound_at")),
                Objects.requireNonNullElse(Utils.isoDatetime(row.get("created_at")), ""),
                Objects.requireNonNullElse(Utils.isoDatetime(row.get("updated_at")), ""),
                text(row.get("updated_by")),
                data);
    }

    private static boolean sameActiveBinding(Map<String, Object> row, LinkBindingCreateBody body,
            List<String> gatewayAuthorities, List<String> runtimeAuthorities) {
        Map<String, Object> data = asStringMap(row.get("data"));
        return gatewayAuthorities.contains(text(row.get("mtls_gateway_endpoint")))
                && runtimeAuthorities.contains(text(row.get("mtls_runtime_endpoint")))
                && Objects.equals(row.get("mtls_binding_id"), body.mtlsBindingId().strip())
                && toLong(row.get("mtls_binding_epoch")) == body.mtlsBindingEpoch()
                && managerFingerprint(data).equals(body.managerCertFingerprint())
                && Objects.equals(row.get("gateway_cert_fingerprint"), body.gatewayCertFingerprint().strip())
                && Objects.equals(row.get("runtime_cert_fingerprint"), body.runtimeCertFingerprint().strip())
                && Objects.equals(row.get("agentserver_cert_fingerprint"),
                        body.agentserverCertFingerprint().strip())
                && Objects.equals(row.get("trust_bundle_ref"), body.trustBundleRef().strip());
    }

    /** Python {@code str((data or {}).get("manager_cert_fingerprint", ""))}. */
    private static String managerFingerprint(Map<String, Object> data) {
        if (data == null || !data.containsKey("manager_cert_fingerprint")) {
            return "";
        }
        Object value = data.get("manager_cert_fingerprint");
        return value == null ? "None" : String.valueOf(value);
    }

    /** Python {@code "integrity" in type(exc).__name__.lower()}, checked along the class hierarchy and causes. */
    private static boolean isIntegrityError(Throwable exc) {
        for (Throwable cur = exc; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            for (Class<?> type = cur.getClass(); type != null; type = type.getSuperclass()) {
                if (type.getSimpleName().toLowerCase(Locale.ROOT).contains("integrity")) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null) {
            return 0L;
        }
        String raw = String.valueOf(value).strip();
        return raw.isEmpty() ? 0L : Long.parseLong(raw);
    }

    /**
     * Python {@code _endpoint_authority}: the lower-cased {@code host:port} authority of a bare authority or an
     * http(s) URL without credentials, path, query or fragment; empty when invalid.
     *
     * @param value endpoint text
     * @return the authority, or empty string
     * @throws IllegalArgumentException for a malformed bracketed (IPv6) netloc, like Python {@code urlsplit}
     */
    static String endpointAuthority(Object value) {
        String text = value == null ? "" : String.valueOf(value).strip();
        if (text.isEmpty()) {
            return "";
        }
        String url = text.contains("://") ? text : "//" + text;
        String scheme = "";
        int colon = url.indexOf(':');
        if (colon > 0 && isAsciiAlpha(url.charAt(0)) && isSchemeText(url.substring(0, colon))) {
            scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
            url = url.substring(colon + 1);
        }
        String netloc = "";
        if (url.startsWith("//")) {
            int end = url.length();
            for (char delim : new char[] {'/', '?', '#'}) {
                int idx = url.indexOf(delim, 2);
                if (idx >= 0 && idx < end) {
                    end = idx;
                }
            }
            netloc = url.substring(2, end);
            url = url.substring(end);
            checkNetlocBrackets(netloc);
        }
        String fragment = "";
        int hash = url.indexOf('#');
        if (hash >= 0) {
            fragment = url.substring(hash + 1);
            url = url.substring(0, hash);
        }
        String query = "";
        int qmark = url.indexOf('?');
        if (qmark >= 0) {
            query = url.substring(qmark + 1);
            url = url.substring(0, qmark);
        }
        String path = url;

        int at = netloc.lastIndexOf('@');
        String userinfo = at >= 0 ? netloc.substring(0, at) : null;
        String hostinfo = at >= 0 ? netloc.substring(at + 1) : netloc;
        String username = null;
        String password = null;
        if (userinfo != null) {
            int sep = userinfo.indexOf(':');
            username = sep >= 0 ? userinfo.substring(0, sep) : userinfo;
            password = sep >= 0 ? userinfo.substring(sep + 1) : null;
        }
        String hostname;
        String port;
        int open = hostinfo.indexOf('[');
        if (open >= 0) {
            String bracketed = hostinfo.substring(open + 1);
            int close = bracketed.indexOf(']');
            hostname = close >= 0 ? bracketed.substring(0, close) : bracketed;
            String rest = close >= 0 ? bracketed.substring(close + 1) : "";
            int sep = rest.indexOf(':');
            port = sep >= 0 ? rest.substring(sep + 1) : "";
        } else {
            int sep = hostinfo.indexOf(':');
            hostname = sep >= 0 ? hostinfo.substring(0, sep) : hostinfo;
            port = sep >= 0 ? hostinfo.substring(sep + 1) : "";
        }

        boolean valid = ("".equals(scheme) || "http".equals(scheme) || "https".equals(scheme))
                && !hostname.isEmpty()
                && portValue(port) > 0
                && (username == null || username.isEmpty())
                && (password == null || password.isEmpty())
                && ("".equals(path) || "/".equals(path))
                && query.isEmpty()
                && fragment.isEmpty();
        return valid ? netloc.toLowerCase(Locale.ROOT) : "";
    }

    /** Python {@code SplitResult.port}: 0 when absent or invalid (Python raises, which the caller maps to ""). */
    private static int portValue(String port) {
        if (port.isEmpty()) {
            return 0;
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                return 0;
            }
        }
        if (port.length() > 5) {
            return 0;
        }
        int number = Integer.parseInt(port);
        return number <= MAX_PORT ? number : 0;
    }

    /** Python {@code urlsplit} bracket validation, raised outside the authority check. */
    private static void checkNetlocBrackets(String netloc) {
        boolean hasOpen = netloc.indexOf('[') >= 0;
        boolean hasClose = netloc.indexOf(']') >= 0;
        if (hasOpen != hasClose) {
            throw new IllegalArgumentException("Invalid IPv6 URL");
        }
        if (!hasOpen) {
            return;
        }
        String hostAndPort = netloc.substring(netloc.lastIndexOf('@') + 1);
        int open = hostAndPort.indexOf('[');
        if (open < 0) {
            return;
        }
        if (open > 0) {
            throw new IllegalArgumentException("Invalid IPv6 URL");
        }
        String bracketed = hostAndPort.substring(open + 1);
        int close = bracketed.indexOf(']');
        String host = close >= 0 ? bracketed.substring(0, close) : bracketed;
        String rest = close >= 0 ? bracketed.substring(close + 1) : "";
        if (!rest.isEmpty() && !rest.startsWith(":")) {
            throw new IllegalArgumentException("Invalid IPv6 URL");
        }
        if (host.startsWith("v")) {
            if (!IPV_FUTURE.matcher(host).matches()) {
                throw new IllegalArgumentException("IPvFuture address is invalid");
            }
            return;
        }
        if (host.indexOf(':') < 0 || !isIpv6Literal(host)) {
            throw new IllegalArgumentException("'" + host + "' does not appear to be an IPv4 or IPv6 address");
        }
    }

    private static boolean isIpv6Literal(String host) {
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = Character.digit(c, 16) >= 0 || c == ':' || c == '.' || c == '%'
                    || Character.isLetterOrDigit(c);
            if (!ok) {
                return false;
            }
        }
        try {
            // A literal containing ':' is parsed as an IPv6 address without any DNS lookup.
            return InetAddress.getByName("[" + host + "]") != null;
        } catch (UnknownHostException exc) {
            return false;
        }
    }

    private static boolean isAsciiAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isSchemeText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(isAsciiAlpha(c) || (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    /** Python {@code _single_pin}: exactly one pinned certificate for the role. */
    private static String singlePin(Map<?, ?> peers, String role) {
        Object pins = peers.get(role);
        if (!(pins instanceof List) || ((List<?>) pins).size() != 1) {
            throw new LinkProfileError("deployment profile requires one " + role + " certificate");
        }
        return String.valueOf(((List<?>) pins).get(0));
    }
}
