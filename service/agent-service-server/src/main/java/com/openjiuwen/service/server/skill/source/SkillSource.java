/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * One configured skill source: a hub with the protocol of SwarmSkills Hub, the only one this server knows.
 *
 * <p>The key {@code auth_ref} of a configuration is not read: the provider of the Python kernel for this protocol sends
 * no credential either, and a template must not be able to send a variable of the server process to any address.
 *
 * @param id identifier the requests name
 * @param displayName name the user sees
 * @param isEnabled whether requests are accepted
 * @param priority position in the list, highest first
 * @param capabilities what the source may be used for
 * @param endpoint base address without a slash at the end; may be unusable, which only a request finds out
 * @param downloads what a download is allowed to do
 * @since 2026-12-28
 */
record SkillSource(String id, String displayName, boolean isEnabled, long priority, Set<String> capabilities,
        String endpoint, ArtifactDownloads.Policy downloads) {
    /** Capability: search the catalogue. */
    static final String SEARCH = "search";

    /** Capability: download a package. */
    static final String GET_ARTIFACT = "get_artifact";

    /** Capability: compare installed skills with the catalogue. */
    static final String CHECK_UPDATES = "check_updates";

    /** Code of a configuration that cannot be used. */
    static final String CODE_MISCONFIGURED = "source_misconfigured";

    private static final String PROVIDER_TYPE = "swarmskillhub";
    private static final Set<String> CAPABILITIES = Set.of(SEARCH, CHECK_UPDATES, GET_ARTIFACT);
    private static final String DEFAULT_ENDPOINT = "https://swarmskills.openjiuwen.com";
    private static final String DEFAULT_DOWNLOAD_HOST = "openjiuwen-market.obs.*.myhuaweicloud.com";
    private static final String DEFAULT_DISPLAY_NAME = "SwarmSkillHub";
    private static final long DEFAULT_MAX_BYTES = 64L * 1024 * 1024;
    private static final double DEFAULT_TIMEOUT_SECONDS = 60;
    private static final double MIN_TIMEOUT_SECONDS = 30;
    private static final double MAX_TIMEOUT_SECONDS = 3600;
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final String ENVIRONMENT_SCHEME = "env://";
    private static final Pattern VARIABLE = Pattern.compile("[A-Z][A-Z0-9_]{0,127}");

    /**
     * Returns the source every user of the personal edition has.
     *
     * @return the source of the public hub
     */
    static SkillSource ofPublicHub() {
        return parse(Map.of("source_id", PROVIDER_TYPE, "provider_type", PROVIDER_TYPE, "priority", 100), name -> null);
    }

    /**
     * Reads the {@code source_entry} of a template.
     *
     * @param entry the entry as the Manager stores it
     * @param environment environment lookup, for an endpoint given by reference
     * @return the source
     * @throws SourceFailure when the entry is invalid
     */
    static SkillSource parse(Map<?, ?> entry, Function<String, String> environment) {
        String id = HubValues.text(entry.get("source_id"));
        if (!ID.matcher(id).matches()) {
            throw misconfigured("invalid source_id: " + id);
        }
        String providerType = HubValues.text(entry.get("provider_type"));
        if (!PROVIDER_TYPE.equals(providerType)) {
            throw misconfigured("provider_type is not registered: " + providerType);
        }
        Set<String> capabilities = capabilities(entry.get("capabilities"));
        Map<?, ?> options = optionsOf(entry.get("options"));
        String displayName = HubValues.text(options.get("display_name"));
        boolean isTlsVerified = flag(entry, "verify_ssl", true);
        boolean isInsecureHttpAllowed = flag(entry, "allow_insecure_http", false);
        String endpoint = endpoint(HubValues.text(entry.get("endpoint_ref")), environment);
        return new SkillSource(id, displayName.isEmpty() ? DEFAULT_DISPLAY_NAME : displayName,
                !entry.containsKey("enabled") || HubValues.isTruthy(entry.get("enabled")), priority(entry),
                capabilities, endpoint,
                downloadPolicy(entry.get("download_policy"), endpoint, isInsecureHttpAllowed, isTlsVerified));
    }

    /**
     * Describes the source without its address.
     *
     * @return the entry of {@code skills.source.providers}
     */
    Map<String, Object> describe() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source_id", id);
        result.put("provider_type", PROVIDER_TYPE);
        result.put("display_name", displayName);
        result.put("enabled", isEnabled);
        result.put("priority", priority);
        result.put("capabilities", List.copyOf(new TreeSet<>(capabilities)));
        return result;
    }

    /**
     * Reads the host of an address.
     *
     * @param address the address
     * @return the host in lower case, empty when the address has none
     */
    static String hostOf(String address) {
        try {
            String host = new URI(address).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (URISyntaxException unusable) {
            return "";
        }
    }

    private static Set<String> capabilities(Object value) {
        if (!HubValues.isTruthy(value)) {
            return CAPABILITIES;
        }
        if (!(value instanceof List<?> values)) {
            throw misconfigured("capabilities must be an array");
        }
        Set<String> result = new TreeSet<>();
        values.forEach(item -> result.add(String.valueOf(item)));
        Set<String> unknown = new TreeSet<>(result);
        unknown.removeAll(CAPABILITIES);
        if (!unknown.isEmpty()) {
            throw misconfigured("provider " + PROVIDER_TYPE + " does not implement " + unknown);
        }
        return Set.copyOf(result);
    }

    private static Map<?, ?> optionsOf(Object value) {
        if (!HubValues.isTruthy(value)) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> options)) {
            throw misconfigured("options must be an object");
        }
        return options;
    }

    private static boolean flag(Map<?, ?> entry, String key, boolean isSetByDefault) {
        if (!entry.containsKey(key)) {
            return isSetByDefault;
        }
        if (!(entry.get(key) instanceof Boolean isSet)) {
            throw misconfigured(key + " must be a boolean");
        }
        return isSet;
    }

    private static long priority(Map<?, ?> entry) {
        try {
            return entry.containsKey("priority") ? HubValues.integer(entry.get("priority")) : 0;
        } catch (NumberFormatException error) {
            throw new SourceFailure(CODE_MISCONFIGURED, "priority must be an integer", error);
        }
    }

    private static String endpoint(String reference, Function<String, String> environment) {
        String address = reference;
        if (reference.startsWith(ENVIRONMENT_SCHEME)) {
            String variable = reference.substring(ENVIRONMENT_SCHEME.length());
            String value = VARIABLE.matcher(variable).matches() ? environment.apply(variable) : null;
            // The reference itself is no address, so requests fail as in Python and not at another hub.
            address = value == null || value.isBlank() ? reference : value.strip();
        }
        return (address.isEmpty() ? DEFAULT_ENDPOINT : address).replaceAll("/+$", "");
    }

    /**
     * The hosts an administrator configured replace the defaults: the hub itself and the store of the public hub.
     *
     * @param value the configured {@code download_policy}; anything but an object counts as empty
     * @param endpoint the base address of the hub, whose host is allowed by default
     * @param isInsecureHttpAllowed whether a package may be downloaded without TLS
     * @param isTlsVerified whether the certificate of a download host is checked
     * @return the hosts and limits that apply to downloads from the source
     */
    private static ArtifactDownloads.Policy downloadPolicy(Object value, String endpoint, boolean isInsecureHttpAllowed,
            boolean isTlsVerified) {
        Map<?, ?> policy = value instanceof Map<?, ?> given ? given : Map.of();
        List<String> hosts = new ArrayList<>();
        Object configured = policy.get("allowed_hosts");
        if (HubValues.isTruthy(configured)) {
            if (!(configured instanceof List<?> values)) {
                throw misconfigured("download_policy.allowed_hosts must be an array");
            }
            values.stream().map(host -> HubValues.text(host).toLowerCase(Locale.ROOT)).filter(host -> !host.isEmpty())
                    .forEach(hosts::add);
        }
        if (hosts.isEmpty()) {
            String own = hostOf(endpoint);
            if (!own.isEmpty()) {
                hosts.add(own);
            }
            hosts.add(DEFAULT_DOWNLOAD_HOST);
        }
        long maxBytes;
        double seconds;
        try {
            maxBytes = policy.containsKey("max_bytes") ? HubValues.integer(policy.get("max_bytes"))
                    : DEFAULT_MAX_BYTES;
            seconds = policy.containsKey("timeout_seconds")
                    ? Double.parseDouble(String.valueOf(policy.get("timeout_seconds"))) : DEFAULT_TIMEOUT_SECONDS;
        } catch (NumberFormatException error) {
            throw new SourceFailure(CODE_MISCONFIGURED, "download policy limits must be numeric", error);
        }
        if (maxBytes <= 0 || !(seconds > 0)) {
            throw misconfigured("download policy limits must be positive");
        }
        double bounded = Math.min(Math.max(seconds, MIN_TIMEOUT_SECONDS), MAX_TIMEOUT_SECONDS);
        Duration timeout = Duration.ofMillis(BigDecimal.valueOf(bounded).movePointRight(3).longValue());
        return new ArtifactDownloads.Policy(hosts, maxBytes, timeout, isInsecureHttpAllowed, isTlsVerified);
    }

    private static SourceFailure misconfigured(String message) {
        return new SourceFailure(CODE_MISCONFIGURED, message);
    }
}
