/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The connector sources of an instance of the enterprise edition: the public hub and what an administrator configured.
 *
 * <p>A source that is configured wrongly is left out and logged. The Python kernel then ignores all of them.
 *
 * @since 2026-12-28
 */
final class McpSources {
    /** The one kind of source there is. */
    static final String PROVIDER_TYPE = "openjiuwen-hub";

    /** Capability to list connectors. */
    static final String SEARCH = "search";

    /** Capability to describe one connector. */
    static final String GET_DETAIL = "get_detail";

    /** Capability to deliver packages. */
    static final String GET_ARTIFACT = "get_artifact";

    private static final Logger log = LoggerFactory.getLogger(McpSources.class);
    private static final Set<String> CAPABILITIES = Set.of(SEARCH, GET_ARTIFACT, GET_DETAIL, "check_updates");
    private static final String DISPLAY_NAME = "OpenJiuwen Hub";
    private static final String PACKAGE_HOST = "openjiuwen-market.obs.*.myhuaweicloud.com";
    private static final int DEFAULT_PRIORITY = 100;
    private static final long MAX_PACKAGE_BYTES = 64L * 1024 * 1024;
    private static final long DEFAULT_TIMEOUT_SECONDS = 60L;
    private static final long MAX_TIMEOUT_SECONDS = 600L;
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern VARIABLE = Pattern.compile("env://([A-Z][A-Z0-9_]{0,127})");

    private final List<Source> all = new ArrayList<>();

    /**
     * Reads the sources.
     *
     * @param rows rows of the slot {@code source_config}, of every kind
     * @param defaultEndpoint address of the public hub
     * @param environment resolves an address given as {@code env://NAME}
     */
    McpSources(List<Map<String, Object>> rows, String defaultEndpoint, Function<String, String> environment) {
        for (Map<String, Object> row : rows) {
            boolean isConnector = "connector".equals(
                    McpServerDefinition.text(row.get("kind")).toLowerCase(Locale.ROOT));
            if (isConnector && !Boolean.FALSE.equals(row.get("enabled"))
                    && row.get("source_entry") instanceof Map<?, ?> entry) {
                add(entry, defaultEndpoint, environment);
            }
        }
        if (all.stream().noneMatch(source -> McpInstallLedger.DEFAULT_SOURCE.equals(source.id()))) {
            all.add(new Source(McpInstallLedger.DEFAULT_SOURCE, DISPLAY_NAME, true, DEFAULT_PRIORITY, CAPABILITIES,
                    defaultEndpoint, policy(Map.of(), defaultEndpoint, false, true)));
        }
        all.sort(Comparator.comparingInt((Source source) -> -source.priority()).thenComparing(Source::id));
    }

    private void add(Map<?, ?> entry, String defaultEndpoint, Function<String, String> environment) {
        try {
            Source source = source(entry, defaultEndpoint, environment);
            require(all.stream().noneMatch(known -> known.id().equals(source.id())), "duplicate source_id");
            all.add(source);
        } catch (IllegalArgumentException e) {
            String id = McpServerDefinition.text(entry.get("source_id"));
            log.warn("Connector source ignored, source={} reason={}", ID.matcher(id).matches() ? id : "(invalid)",
                    e.getMessage());
        }
    }

    /**
     * One source.
     *
     * @param id source id
     * @param displayName name for the user
     * @param isEnabled whether it may be used
     * @param priority sources with a higher one come first
     * @param capabilities what it may be used for
     * @param endpoint base address
     * @param downloads what a download from it is allowed to do
     */
    record Source(String id, String displayName, boolean isEnabled, int priority, Set<String> capabilities,
            String endpoint, ArtifactDownloads.Policy downloads) {
    }

    /**
     * Describes the sources for the WebUI.
     *
     * @return one object per source, by priority
     */
    List<Map<String, Object>> descriptions() {
        return all.stream().map(source -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("source_id", source.id());
            result.put("provider_type", PROVIDER_TYPE);
            result.put("display_name", source.displayName());
            result.put("enabled", source.isEnabled());
            result.put("priority", source.priority());
            result.put("capabilities", List.copyOf(new TreeSet<>(source.capabilities())));
            return result;
        }).toList();
    }

    /**
     * Finds a source.
     *
     * @param id source id
     * @param capability what it is needed for
     * @return the source, empty when there is none, it is switched off or must not be used for this
     */
    Optional<Source> find(String id, String capability) {
        return all.stream().filter(source -> source.id().equals(id) && source.isEnabled()
                && source.capabilities().contains(capability)).findFirst();
    }

    private static Source source(Map<?, ?> entry, String defaultEndpoint, Function<String, String> environment) {
        String id = McpServerDefinition.text(entry.get("source_id"));
        require(ID.matcher(id).matches(), "invalid source_id");
        require(PROVIDER_TYPE.equals(McpServerDefinition.text(entry.get("provider_type"))),
                "provider_type is not registered");
        Set<String> capabilities = new TreeSet<>(McpServerDefinition.textList(entry.get("capabilities")));
        require(CAPABILITIES.containsAll(capabilities), "the provider does not implement every capability");
        String endpoint = McpServerDefinition.text(entry.get("endpoint_ref"));
        Matcher variable = VARIABLE.matcher(endpoint);
        if (variable.matches()) {
            endpoint = McpServerDefinition.text(environment.apply(variable.group(1)));
            require(!endpoint.isEmpty(), "the variable of endpoint_ref is not set");
        }
        if (endpoint.isEmpty()) {
            endpoint = defaultEndpoint;
        }
        Map<?, ?> options = entry.get("options") instanceof Map<?, ?> given ? given : Map.of();
        String name = McpServerDefinition.text(options.get("display_name"));
        Map<?, ?> policy = entry.get("download_policy") instanceof Map<?, ?> given ? given : Map.of();
        return new Source(id, name.isEmpty() ? DISPLAY_NAME : name, !Boolean.FALSE.equals(entry.get("enabled")),
                entry.get("priority") instanceof Number priority ? priority.intValue() : 0,
                capabilities.isEmpty() ? CAPABILITIES : capabilities, endpoint,
                policy(policy, endpoint, Boolean.TRUE.equals(entry.get("allow_insecure_http")),
                        !Boolean.FALSE.equals(entry.get("verify_ssl"))));
    }

    private static ArtifactDownloads.Policy policy(Map<?, ?> policy, String endpoint, boolean isInsecureHttpAllowed,
            boolean isTlsVerified) {
        List<String> hosts = new ArrayList<>(McpServerDefinition.textList(policy.get("allowed_hosts")).stream()
                .map(host -> host.strip().toLowerCase(Locale.ROOT)).filter(host -> !host.isEmpty()).toList());
        if (hosts.isEmpty()) {
            hosts.addAll(List.of(hostOf(endpoint), PACKAGE_HOST));
        }
        long bytes = policy.get("max_bytes") instanceof Number number ? number.longValue() : MAX_PACKAGE_BYTES;
        long seconds = policy.get("timeout_seconds") instanceof Number number ? (long) Math.ceil(number.doubleValue())
                : DEFAULT_TIMEOUT_SECONDS;
        require(bytes > 0 && seconds > 0, "download policy limits must be positive");
        return new ArtifactDownloads.Policy(hosts, bytes, Duration.ofSeconds(Math.min(seconds, MAX_TIMEOUT_SECONDS)),
                isInsecureHttpAllowed, isTlsVerified);
    }

    private static String hostOf(String endpoint) {
        String host = null;
        try {
            host = URI.create(endpoint).getHost();
        } catch (IllegalArgumentException e) {
            // Not passed on: the text repeats the address, which can hold a password.
            log.debug("Address of a connector source is malformed");
        }
        require(host != null, "endpoint_ref is not an address");
        return host.toLowerCase(Locale.ROOT);
    }

    private static void require(boolean isValid, String message) {
        if (!isValid) {
            throw new IllegalArgumentException(message);
        }
    }
}
