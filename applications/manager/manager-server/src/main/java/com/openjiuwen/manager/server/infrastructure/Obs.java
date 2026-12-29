/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Port of manager_server/infrastructure/obs.py.
 *
 * <p>Basic object storage (MinIO / OBS) client. Credentials come from {@code settings.OBS_*}; the client is
 * built lazily per call, so a missing or unreachable store only affects the caller and never blocks the
 * management plane from starting.
 *
 * @since 2026-12-18
 */
@Component
public class Obs {
    private static final Set<String> SSL_VERIFY_OFF = Set.of("", "0", "false", "no", "off");

    private static final Set<String> SECURE_ON = Set.of("true", "1", "yes");

    private final Settings settings;

    private final Environment environment;

    /**
     * Result of {@link #getClient()}: Python's {@code (Minio client, bucket)} tuple.
     *
     * <p>Port of manager_server/infrastructure/obs.py (return value of {@code get_client()}).
     *
     * @param client the object storage client
     * @param bucket bucket name
     */
    public record ClientAndBucket(ObsClient client, String bucket) {
    }

    /**
     * Endpoint parts as returned by Python {@code urllib.parse.urlsplit}.
     *
     * <p>Port of manager_server/infrastructure/obs.py ({@code SplitResult} fields used by {@code _obs_authority}).
     *
     * @param scheme lower-cased scheme
     * @param netloc network location as written
     * @param path path
     * @param hostname lower-cased host name without port / user info (IPv6 without brackets)
     * @param username user name, {@code null} when absent
     * @param port raw port text, {@code null} when absent or empty
     */
    record SplitUrl(String scheme, String netloc, String path, String hostname, String username, String port) {
    }

    /**
     * Endpoint authority and addressing style.
     *
     * <p>Port of manager_server/infrastructure/obs.py (return value of {@code _obs_authority}).
     *
     * @param authority SDK endpoint {@code host[:port]}
     * @param virtualHost whether virtual-host-style addressing is required
     */
    record Authority(String authority, boolean virtualHost) {
    }

    /**
     * Creates the bean.
     *
     * @param settings application settings ({@code OBS_*})
     * @param environment Spring environment (for {@code JIUWENSWARM_SSL_VERIFY}, read via {@code os.getenv})
     */
    public Obs(Settings settings, Environment environment) {
        this.settings = settings;
        this.environment = environment;
    }

    private boolean sslVerify() {
        // Verify certificates by default (secure default); only an explicit false/0/off/no/empty string turns it
        // off (e.g. a bundled MinIO with a self-signed certificate, or plain HTTP).
        String raw = environment.getProperty("JIUWENSWARM_SSL_VERIFY", "true");
        return !SSL_VERIFY_OFF.contains(raw.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the SDK endpoint and whether virtual-host addressing is required.
     *
     * <p>Mirrors {@code AttachmentStore.from_env()} in AgentServer so the manager and the agentserver sign
     * requests against Huawei OBS the same way.
     *
     * @param parsed split endpoint
     * @param bucket bucket name
     * @return the authority
     * @throws IllegalArgumentException when the endpoint carries user info or an invalid port
     */
    static Authority obsAuthority(SplitUrl parsed, String bucket) {
        String regionalHost = stripTrailingDots(parsed.hostname() == null ? "" : parsed.hostname());
        // A bucket-prefixed OBS setting still uses the regional endpoint in MinIO so it adds the bucket exactly
        // once when signing requests.
        if (regionalHost.startsWith(bucket + ".obs.")) {
            regionalHost = regionalHost.substring(bucket.length() + 1);
        }
        if (!(regionalHost.startsWith("obs.") && regionalHost.contains(".myhuaweicloud."))) {
            return new Authority(parsed.netloc(), false);
        }
        if (parsed.username() != null) {
            throw new IllegalArgumentException("OBS_URL must not contain user information");
        }
        int defaultPort = "https".equals(parsed.scheme()) ? 443 : 80;
        Integer port = parsePort(parsed.port());
        if (port != null && port != defaultPort) {
            return new Authority(regionalHost + ":" + port, true);
        }
        return new Authority(regionalHost, true);
    }

    private static String stripTrailingDots(String host) {
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return host.substring(0, end);
    }

    private static Integer parsePort(String raw) {
        Integer out = null;
        if (raw != null) {
            if (!raw.matches("\\d+")) {
                throw new IllegalArgumentException("Port could not be cast to integer value as " + raw);
            }
            int value = Integer.parseInt(raw.length() > 6 ? "999999" : raw);
            if (value > 65535) {
                throw new IllegalArgumentException("Port out of range 0-65535");
            }
            out = value;
        }
        return out;
    }

    /**
     * Python {@code urllib.parse.urlsplit} for the parts {@code get_client()} inspects.
     *
     * @param url URL text containing {@code ://}
     * @return the split URL
     */
    static SplitUrl urlsplit(String url) {
        int sep = url.indexOf("://");
        String scheme = url.substring(0, sep).toLowerCase(Locale.ROOT);
        String rest = url.substring(sep + 3);
        int netEnd = indexOfAny(rest, "/?#");
        String netloc = netEnd < 0 ? rest : rest.substring(0, netEnd);
        String tail = netEnd < 0 ? "" : rest.substring(netEnd);
        int pathEnd = indexOfAny(tail, "?#");
        String path = pathEnd < 0 ? tail : tail.substring(0, pathEnd);
        String userinfo = null;
        String hostport = netloc;
        int at = netloc.lastIndexOf('@');
        if (at >= 0) {
            userinfo = netloc.substring(0, at);
            hostport = netloc.substring(at + 1);
        }
        String username = userinfo == null ? null : userinfo.split(":", 2)[0];
        String hostname;
        String port = null;
        if (hostport.startsWith("[")) {
            int close = hostport.indexOf(']');
            hostname = close < 0 ? hostport.substring(1) : hostport.substring(1, close);
            String after = close < 0 ? "" : hostport.substring(close + 1);
            if (after.startsWith(":") && after.length() > 1) {
                port = after.substring(1);
            }
        } else {
            int colon = hostport.indexOf(':');
            hostname = colon < 0 ? hostport : hostport.substring(0, colon);
            if (colon >= 0 && colon + 1 < hostport.length()) {
                port = hostport.substring(colon + 1);
            }
        }
        hostname = hostname.isEmpty() ? null : hostname.toLowerCase(Locale.ROOT);
        return new SplitUrl(scheme, netloc, path, hostname, username, port);
    }

    private static int indexOfAny(String text, String chars) {
        for (int k = 0; k < text.length(); k++) {
            if (chars.indexOf(text.charAt(k)) >= 0) {
                return k;
            }
        }
        return -1;
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    /**
     * Returns {@code (client, bucket)}; raises an {@link ObsError} subclass when not configured or when the
     * endpoint is invalid.
     *
     * @return the client and bucket
     * @throws ObsNotConfiguredError when {@code OBS_URL}, keys or bucket are missing
     * @throws ObsEndpointInvalidError when {@code OBS_URL} is invalid
     */
    public ClientAndBucket getClient() {
        String endpoint = clean(settings.obsUrl());
        String access = clean(settings.obsAccessKey());
        String secret = clean(settings.obsSecretKey());
        String bucket = clean(settings.obsBucket());
        if (endpoint.isEmpty() || access.isEmpty() || secret.isEmpty() || bucket.isEmpty()) {
            throw new ObsNotConfiguredError("object storage is not configured");
        }
        boolean secure = SECURE_ON.contains(clean(settings.obsSecure()).toLowerCase(Locale.ROOT));
        String url = endpoint.contains("://") ? endpoint : (secure ? "https" : "http") + "://" + endpoint;
        SplitUrl parsed = urlsplit(url);
        if (!Set.of("http", "https").contains(parsed.scheme()) || parsed.netloc().isEmpty()
                || !(parsed.path().isEmpty() || parsed.path().equals("/"))) {
            throw new ObsEndpointInvalidError("object storage endpoint is invalid");
        }
        Authority authority;
        try {
            authority = obsAuthority(parsed, bucket);
        } catch (IllegalArgumentException ex) {
            throw new ObsEndpointInvalidError("object storage endpoint is invalid", ex);
        }
        String region = settings.obsRegion();
        if (region == null || region.isEmpty()) {
            region = "default";
        }
        ObsClient client = new ObsClient(new ObsClient.Config(authority.authority(), "https".equals(parsed.scheme()),
                authority.virtualHost(), access, secret, region, sslVerify()));
        return new ClientAndBucket(client, bucket);
    }
}
