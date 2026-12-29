/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Port of manager_server/infrastructure/obs.py.
 *
 * <p>Minimal S3 (MinIO / Huawei OBS) client standing in for the {@code minio.Minio} SDK object returned by
 * {@code get_client()}: AWS Signature V4, path-style or virtual-host-style addressing, and the two read
 * operations the Manager uses ({@code stat_object}, {@code get_object}). The HTTP client mirrors
 * {@code _obs_http_client()}: 5 s connect timeout, 60 s read timeout, no retries, certificate verification
 * unless explicitly disabled.
 *
 * @since 2026-12-18
 */
public class ObsClient {
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'",
            Locale.ROOT);

    private static final DateTimeFormatter AMZ_DAY = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT);

    private static final Pattern XML_CODE = Pattern.compile("<Code>([^<]*)</Code>");

    private static final Pattern XML_MESSAGE = Pattern.compile("<Message>([^<]*)</Message>");

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final String scheme;

    private final String authority;

    private final boolean virtualHost;

    private final String accessKey;

    private final String secretKey;

    private final String region;

    private final HttpClient http;

    private final Clock clock;

    private final Config config;

    /**
     * Result of {@link #statObject(String, String)}.
     *
     * <p>Port of manager_server/infrastructure/obs.py (MinIO {@code Object} returned by {@code stat_object}).
     *
     * @param metadata response headers, keys lower-cased (e.g. {@code x-amz-meta-sha256})
     * @param size object size in bytes, -1 when unknown
     */
    public record ObjectStat(Map<String, String> metadata, long size) {
    }

    /**
     * Connection settings of an {@link ObsClient}.
     *
     * <p>Port of manager_server/infrastructure/obs.py (arguments of the {@code Minio(...)} constructor).
     *
     * @param authority endpoint {@code host[:port]}
     * @param secure use HTTPS
     * @param virtualHost use virtual-host-style addressing ({@code bucket.host})
     * @param accessKey access key
     * @param secretKey secret key
     * @param region signing region
     * @param verifyTls verify server certificates and host names
     */
    public record Config(String authority, boolean secure, boolean virtualHost, String accessKey, String secretKey,
            String region, boolean verifyTls) {
        @Override
        public String toString() {
            return "Config[authority=" + authority + ", secure=" + secure + ", virtualHost=" + virtualHost
                    + ", region=" + region + ", verifyTls=" + verifyTls + "]";
        }
    }

    /**
     * Creates the client.
     *
     * @param config connection settings
     */
    public ObsClient(Config config) {
        this(config, Clock.systemUTC());
    }

    /**
     * Creates the client with an explicit clock (for request signing tests).
     *
     * @param config connection settings
     * @param clock clock used for {@code x-amz-date}
     */
    public ObsClient(Config config, Clock clock) {
        boolean verifyTls = config.verifyTls();
        this.config = config;
        this.scheme = config.secure() ? "https" : "http";
        this.authority = config.authority();
        this.virtualHost = config.virtualHost();
        this.accessKey = config.accessKey();
        this.secretKey = config.secretKey();
        this.region = config.region();
        this.clock = clock;
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (!verifyTls) {
            builder.sslContext(trustAllContext());
        }
        this.http = builder.build();
    }

    /**
     * Connection settings the client was built with (the MinIO constructor arguments).
     *
     * @return the settings
     */
    public Config config() {
        return config;
    }

    /**
     * Returns the endpoint authority ({@code host[:port]}).
     *
     * @return the authority
     */
    public String authority() {
        return authority;
    }

    /**
     * Whether virtual-host-style addressing is enabled (MinIO {@code enable_virtual_style_endpoint()}).
     *
     * @return true for virtual-host style
     */
    public boolean isVirtualHost() {
        return virtualHost;
    }

    /**
     * {@code HEAD} an object.
     *
     * @param bucket bucket name
     * @param objectKey object key
     * @return the object metadata
     * @throws ObsStorageError when the store answers with an S3 error
     * @throws IOException on transport failure or an unexpected status
     */
    public ObjectStat statObject(String bucket, String objectKey) throws IOException {
        HttpResponse<byte[]> response = send("HEAD", bucket, objectKey, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() >= 300) {
            throw error(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        response.headers().map().forEach((k, v) -> metadata.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
        long size = response.headers().firstValueAsLong("content-length").orElse(-1L);
        return new ObjectStat(metadata, size);
    }

    /**
     * {@code GET} an object; the caller must close the stream.
     *
     * @param bucket bucket name
     * @param objectKey object key
     * @return the object body stream
     * @throws ObsStorageError when the store answers with an S3 error
     * @throws IOException on transport failure or an unexpected status
     */
    public InputStream getObject(String bucket, String objectKey) throws IOException {
        HttpResponse<InputStream> response = send("GET", bucket, objectKey, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() >= 300) {
            String body;
            try (InputStream in = response.body()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            throw error(response.statusCode(), body);
        }
        return response.body();
    }

    private <T> HttpResponse<T> send(String method, String bucket, String objectKey,
            HttpResponse.BodyHandler<T> handler) throws IOException {
        String encodedKey = HttpRelay.quote(objectKey);
        String host = virtualHost ? bucket + "." + authority : authority;
        String path = virtualHost ? "/" + encodedKey : "/" + bucket + "/" + encodedKey;
        URI uri = URI.create(scheme + "://" + host + path);
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZoneOffset.UTC);
        String amzDate = AMZ_DATE.format(now);
        String day = AMZ_DAY.format(now);
        String hostHeader = hostHeader(uri);
        String signedHeaders = "host;x-amz-content-sha256;x-amz-date";
        String canonical = method + "\n" + path + "\n\n"
                + "host:" + hostHeader + "\n"
                + "x-amz-content-sha256:" + EMPTY_SHA256 + "\n"
                + "x-amz-date:" + amzDate + "\n\n"
                + signedHeaders + "\n" + EMPTY_SHA256;
        String scope = day + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n" + sha256Hex(canonical);
        String signature;
        try {
            byte[] key = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), day);
            key = hmac(key, region);
            key = hmac(key, "s3");
            key = hmac(key, "aws4_request");
            signature = HexFormat.of().formatHex(hmac(key, stringToSign));
        } catch (GeneralSecurityException ex) {
            throw new IOException("request signing failed", ex);
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(READ_TIMEOUT)
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("x-amz-content-sha256", EMPTY_SHA256)
                .header("x-amz-date", amzDate)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                        + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature)
                .build();
        try {
            return http.send(request, handler);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("object storage request interrupted", ex);
        }
    }

    private static String hostHeader(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port == -1 || ("https".equals(uri.getScheme()) ? port == 443 : port == 80);
        return defaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    private static ObsStorageError error(int status, String body) throws IOException {
        Matcher code = XML_CODE.matcher(body);
        if (code.find()) {
            Matcher message = XML_MESSAGE.matcher(body);
            return new ObsStorageError(code.group(1), message.find() ? message.group(1) : "", status);
        }
        String mapped;
        switch (status) {
            case 301 -> mapped = "PermanentRedirect";
            case 307 -> mapped = "Redirect";
            case 400 -> mapped = "BadRequest";
            case 403 -> mapped = "AccessDenied";
            case 404 -> mapped = "NoSuchKey";
            case 405, 501 -> mapped = "MethodNotAllowed";
            default -> mapped = "";
        }
        if (mapped.isEmpty()) {
            throw new IOException("server failed with HTTP status code " + status);
        }
        return new ObsStorageError(mapped, "", status);
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static byte[] hmac(byte[] key, String data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Builds an SSL context that accepts any certificate and host name, used only when
     * {@code JIUWENSWARM_SSL_VERIFY} explicitly disables verification (urllib3 {@code CERT_NONE}).
     */
    private static SSLContext trustAllContext() {
        TrustManager trustAll = new X509ExtendedTrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                // Verification explicitly disabled by configuration.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                // Verification explicitly disabled by configuration.
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
                // Verification explicitly disabled by configuration.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
                // Verification explicitly disabled by configuration.
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
                // Verification explicitly disabled by configuration.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
                // Verification explicitly disabled by configuration.
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {trustAll}, new SecureRandom());
            return context;
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("TLS context unavailable", ex);
        }
    }
}
