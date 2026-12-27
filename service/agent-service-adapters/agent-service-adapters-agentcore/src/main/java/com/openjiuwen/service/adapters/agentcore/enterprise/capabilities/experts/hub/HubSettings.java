/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * The Hub address, credentials and limits, read from the deployment environment (port of the Python
 * {@code hub_client} and {@code hub_package_downloader} settings).
 *
 * @param baseUrl the Hub base URL
 * @param userToken the bearer token, empty when none is configured
 * @param systemToken the system token, which wins over the user token, empty when none is configured
 * @param timeout the request timeout
 * @param isVerifySsl whether the TLS certificate of the Hub is verified
 * @param allowedDownloadHosts the hosts a package may be downloaded from
 * @since 2026-12-23
 */
public record HubSettings(String baseUrl, String userToken, String systemToken, Duration timeout, boolean isVerifySsl,
        List<String> allowedDownloadHosts) {
    /** Default Hub base URL. */
    public static final String DEFAULT_BASE_URL = "https://swarmskills.openjiuwen.com";

    /** Environment variable that names the Hub base URL. */
    public static final String BASE_URL_ENVIRONMENT = "TEAM_SKILLS_HUB_BASE_URL";

    /** Environment variable that carries the user bearer token. */
    public static final String USER_TOKEN_ENVIRONMENT = "TEAM_SKILLS_HUB_USER_TOKEN";

    /** Environment variable that carries the system token. */
    public static final String SYSTEM_TOKEN_ENVIRONMENT = "TEAM_SKILLS_HUB_SYSTEM_TOKEN";

    /** Environment variable that overrides the request timeout, in seconds. */
    public static final String TIMEOUT_ENVIRONMENT = "TEAM_SKILLS_HUB_TIMEOUT";

    /** Environment variable that turns the TLS certificate check off. */
    public static final String VERIFY_SSL_ENVIRONMENT = "TEAM_SKILLS_HUB_VERIFY_SSL";

    /** Environment variable that allows plain HTTP outside loopback. */
    public static final String ALLOW_INSECURE_HTTP_ENVIRONMENT = "TEAM_SKILLS_HUB_ALLOW_INSECURE_HTTP";

    /** Environment variable that overrides the download host whitelist, comma separated. */
    public static final String ALLOWED_DOWNLOAD_HOSTS_ENVIRONMENT = "TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS";

    /** Default timeout of one Hub request. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

    /** Default download host whitelist, the same patterns as the Python downloader. */
    public static final List<String> DEFAULT_ALLOWED_DOWNLOAD_HOSTS = List.of(
            "openjiuwen-market.obs.*.myhuaweicloud.com", "*.obs.*.myhuaweicloud.com");
    private static final Set<String> TRUE_VALUES = Set.of("1", "true", "yes", "on", "enabled");
    private static final Set<String> FALSE_VALUES = Set.of("false", "0", "no", "off");

    /**
     * Reads the settings from the environment, validating the base URL the way the Python client does.
     *
     * @param environment the environment variables
     * @return the settings
     * @throws IllegalArgumentException when the base URL is not a valid HTTP(S) URL or uses plain HTTP for a
     *                                  non-loopback host without the insecure HTTP switch
     */
    public static HubSettings fromEnvironment(Function<String, String> environment) {
        String configured = environment.apply(BASE_URL_ENVIRONMENT);
        String baseUrl = (configured == null || configured.isBlank() ? DEFAULT_BASE_URL : configured.strip())
                .replaceAll("/+$", "");
        URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Hub base_url must be an absolute HTTP(S) URL", error);
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || !("http".equalsIgnoreCase(uri.getScheme())
                || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("Hub base_url must be an absolute HTTP(S) URL");
        }
        boolean isLoopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1");
        if ("http".equalsIgnoreCase(uri.getScheme()) && !isLoopback
                && !TRUE_VALUES.contains(text(environment.apply(ALLOW_INSECURE_HTTP_ENVIRONMENT)).toLowerCase(
                Locale.ROOT))) {
            throw new IllegalArgumentException("Hub base_url must use HTTPS outside loopback development");
        }
        Duration timeout = DEFAULT_TIMEOUT;
        String rawTimeout = text(environment.apply(TIMEOUT_ENVIRONMENT));
        if (!rawTimeout.isEmpty()) {
            try {
                timeout = Duration.ofMillis((long) (Double.parseDouble(rawTimeout) * 1000));
            } catch (NumberFormatException ignored) {
                // An unreadable timeout keeps the default, as in Python.
            }
        }
        boolean isVerifySsl = !FALSE_VALUES.contains(text(environment.apply(VERIFY_SSL_ENVIRONMENT))
                .toLowerCase(Locale.ROOT));
        List<String> hosts = new ArrayList<>(DEFAULT_ALLOWED_DOWNLOAD_HOSTS);
        String rawHosts = text(environment.apply(ALLOWED_DOWNLOAD_HOSTS_ENVIRONMENT));
        if (!rawHosts.isEmpty()) {
            hosts.clear();
            for (String part : rawHosts.split(",")) {
                if (!part.isBlank()) {
                    hosts.add(part.strip().toLowerCase(Locale.ROOT));
                }
            }
        }
        return new HubSettings(baseUrl, text(environment.apply(USER_TOKEN_ENVIRONMENT)),
                text(environment.apply(SYSTEM_TOKEN_ENVIRONMENT)), timeout, isVerifySsl, List.copyOf(hosts));
    }

    /**
     * Returns the headers that carry the configured credential.
     *
     * @return the headers that carry the configured credential; empty when no token is configured
     */
    public java.util.Map<String, String> authHeaders() {
        if (!systemToken.isEmpty()) {
            return java.util.Map.of("X-System-Token", systemToken);
        }
        if (!userToken.isEmpty()) {
            return java.util.Map.of("Authorization", "Bearer " + userToken);
        }
        return java.util.Map.of();
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }
}
