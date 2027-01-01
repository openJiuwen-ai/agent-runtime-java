/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Launch client for the personal {@code agent-memory} Portal.
 *
 * <p>The client never owns memory lifecycle state. It reads the installation
 * token already written by the personal memory installation and calls the
 * existing {@code /portal/api/launch} contract. The PID and all Portal state
 * remain in the Python service.
 *
 * @since 0.1.0
 */
public final class PersonalMemoryPortalClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LAUNCH_PATH = "/portal/api/launch";
    private static final Pattern SAFE_INSTALL_ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}");

    private final URI baseUri;
    private final String installId;
    private final Path installHome;
    private final Duration timeout;
    private final HttpClient httpClient;

    /**
     * Creates a Portal client.
     *
     * @param baseUri     personal memory HTTP endpoint
     * @param installId   installed personal memory identity; never a client input
     * @param installHome personal memory home containing {@code installs/<id>/token}
     * @param timeout     launch timeout
     */
    public PersonalMemoryPortalClient(URI baseUri, String installId, Path installHome, Duration timeout) {
        this.baseUri = requireLoopbackHttp(baseUri);
        this.installId = installId == null ? "" : installId.strip();
        this.installHome = installHome == null ? Path.of("") : installHome.toAbsolutePath().normalize();
        this.timeout = timeout == null || timeout.isNegative() || timeout.isZero()
                ? Duration.ofSeconds(15) : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * Launches a Portal session for the already-installed memory identity.
     *
     * @return launch result, or an unavailable result when the installation
     * token is missing, the service is unreachable, or the service
     * rejects the launch
     */
    public PortalLaunch open() {
        if (!hasValidInstallId()) {
            return PortalLaunch.unavailable();
        }
        String token;
        try {
            token = installationToken();
        } catch (IOException error) {
            return PortalLaunch.unavailable();
        }
        if (token.isEmpty()) {
            return PortalLaunch.unavailable();
        }
        Map<String, Object> payload = launchPayload();

        try {
            HttpRequest request = HttpRequest.newBuilder(baseUri.resolve(LAUNCH_PATH))
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Origin", baseUri.toString().replaceAll("/+$", ""))
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return PortalLaunch.unavailable();
            }
            JsonNode result = JSON.readTree(response.body());
            String portalUrl = result.path("portal_url").asText("").strip();
            if (portalUrl.isEmpty()) {
                return PortalLaunch.unavailable();
            }
            requireLoopbackHttpWithPort(URI.create(portalUrl));
            return PortalLaunch.available(portalUrl);
        } catch (IOException | IllegalArgumentException error) {
            return PortalLaunch.unavailable();
        } catch (InterruptedException interrupted) {
            return PortalLaunch.unavailable();
        }
    }

    /**
     * Returns the installation token the Python personal memory owner has
     * already written. The Java side never creates or rotates this credential.
     *
     * @return the bearer token, stripped of surrounding whitespace
     * @throws IOException when the token file is missing or unreadable
     */
    public String installationToken() throws IOException {
        if (!hasValidInstallId()) {
            throw new IOException("personal memory install id is invalid");
        }
        Path tokenFile = installHome.resolve("installs").resolve(installId).resolve("token");
        return Files.readString(tokenFile, StandardCharsets.UTF_8).strip();
    }

    /**
     * Reads the scope dimensions recorded by the Python installation owner.
     *
     * @return the installation scope, empty when the record is missing or invalid
     */
    public InstallationScope installationScope() {
        if (!hasValidInstallId()) {
            return InstallationScope.EMPTY;
        }
        Path record = installHome.resolve("installs").resolve(installId).resolve("install.json");
        try {
            JsonNode install = JSON.readTree(record.toFile());
            JsonNode actor = install.path("actor");
            String space = install.path("project").asText("").strip();
            String agent = actor.path("agent").asText("").strip();
            String org = actor.path("org").asText("").strip();
            String user = actor.path("user").asText("").strip();
            if (org.isEmpty() || user.isEmpty()) {
                org = install.path("org").asText("").strip();
                user = install.path("user").asText("").strip();
            }
            if (agent.isEmpty()) {
                agent = "main_agent";
            }
            // Portal launch only needs the write target (space + agent). Older
            // installation records may omit org/user; tenant memory lifecycle
            // separately requires the complete identity before attaching scope.
            if (space.isEmpty() || !isSafePathPart(agent)) {
                return InstallationScope.EMPTY;
            }
            return new InstallationScope(org, space, user, agent);
        } catch (IOException | RuntimeException error) {
            return InstallationScope.EMPTY;
        }
    }

    private Map<String, Object> launchPayload() {
        InstallationScope scope = installationScope();
        if (scope.space().isEmpty() || scope.agent().isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, Object> writeTarget = new LinkedHashMap<>();
            writeTarget.put("space", scope.space());
            writeTarget.put("agent", scope.agent());
            writeTarget.put("session", "");
            return Map.of("write_target", writeTarget);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return Map.of();
        }
    }

    private static String toJson(Map<String, Object> payload) {
        try {
            return JSON.writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return "{}";
        }
    }

    private static URI requireLoopbackHttp(URI uri) {
        URI validated = requireLoopbackUri(uri);
        if (validated.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Portal endpoint must not carry credentials");
        }
        return validated;
    }

    private static URI requireLoopbackHttpWithPort(URI uri) {
        URI validated = requireLoopbackHttp(uri);
        if (validated.getPort() <= 0 || validated.getPort() > 65535) {
            throw new IllegalArgumentException("Portal URL must carry a loopback port");
        }
        return validated;
    }

    private static URI requireLoopbackUri(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("Portal endpoint is required");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
        if (!("http".equals(scheme) || "https".equals(scheme))
                || !("localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host))) {
            throw new IllegalArgumentException("Portal endpoint must be loopback HTTP(S)");
        }
        return uri;
    }

    private boolean hasValidInstallId() {
        return installId != null && SAFE_INSTALL_ID.matcher(installId).matches();
    }

    private static boolean isSafePathPart(String value) {
        return !".".equals(value) && !"..".equals(value)
                && value.indexOf('/') < 0 && value.indexOf('\\') < 0;
    }

    /**
     * Scope recorded by the Python personal memory installation.
     */
    public record InstallationScope(String org, String space, String user, String agent) {
        /** Empty installation scope. */
        public static final InstallationScope EMPTY = new InstallationScope("", "", "", "");
    }

    /**
     * Result of one Portal launch attempt.
     */
    public record PortalLaunch(boolean isAvailable, String portalUrl) {

        /**
         * Creates an available launch result.
         *
         * @param portalUrl validated Portal URL
         * @return available result
         */
        public static PortalLaunch available(String portalUrl) {
            return new PortalLaunch(true, portalUrl);
        }

        /**
         * Creates an unavailable launch result.
         *
         * @return unavailable result
         */
        public static PortalLaunch unavailable() {
            return new PortalLaunch(false, "");
        }
    }
}
