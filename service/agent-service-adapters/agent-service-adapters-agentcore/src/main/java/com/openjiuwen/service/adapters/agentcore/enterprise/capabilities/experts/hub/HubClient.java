/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The Hub HTTP client (port of the Python {@code hub_client} for the agent template flow).
 *
 * <p>The endpoints follow the Python client: the catalog is searched with
 * {@code GET /api/v1/plugins?asset_id=...}, one version is read with
 * {@code GET /api/v1/plugins/{id}/versions/{version}}, and the download information with
 * {@code GET /api/v1/artifacts/{id}?is_cli_download=false&version=...}. The credential headers come from
 * {@link HubSettings}. The transport can be replaced in tests through {@link JsonFetcher} and
 * {@link ByteFetcher}.
 *
 * @since 2026-12-23
 */
public final class HubClient {
    private static final Logger LOG = LoggerFactory.getLogger(HubClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HubSettings settings;
    private final JsonFetcher jsonFetcher;
    private final ByteFetcher byteFetcher;

    /**
     * Creates the client with the JDK HTTP client. The credential goes to the hub only, not to a download host.
     *
     * @param settings the Hub endpoint and credential
     */
    public HubClient(HubSettings settings) {
        this(settings, null, null);
    }

    /**
     * Creates the client with injected fetchers, for tests; a missing fetcher uses the JDK HTTP client.
     *
     * @param settings the Hub endpoint and credential
     * @param jsonFetcher the fetcher of JSON documents, {@code null} for the JDK HTTP client
     * @param byteFetcher the fetcher of byte content, {@code null} for the JDK HTTP client
     */
    public HubClient(HubSettings settings, JsonFetcher jsonFetcher, ByteFetcher byteFetcher) {
        this.settings = settings;
        this.jsonFetcher = jsonFetcher != null ? jsonFetcher : path -> new String(bytes(get(http(settings),
                settings, settings.authHeaders(), settings.baseUrl() + path)), StandardCharsets.UTF_8);
        this.byteFetcher = byteFetcher != null ? byteFetcher : url -> download(settings, url);
    }

    /** A Hub failure with a message the gateway can show. */
    public static final class HubException extends RuntimeException {
        /**
         * Creates the failure.
         *
         * @param message what failed
         */
        public HubException(String message) {
            super(message);
        }
    }

    /** One resolved Hub asset version, with the content update time in epoch milliseconds. */
    public record AssetDetail(String assetId, String version, String packageName, String displayName,
            long updateTime) {
    }

    /** The download information of one Hub artifact. */
    public record Download(String assetId, String version, String downloadUrl, String checksumSha256,
            String packageName) {
    }

    /** Fetches one JSON document by its path and query. */
    @FunctionalInterface
    public interface JsonFetcher {
        /**
         * Fetches one JSON document.
         *
         * @param pathAndQuery the path and query starting with {@code /}
         * @return the response body
         */
        String get(String pathAndQuery);
    }

    /** Fetches one URL. */
    @FunctionalInterface
    public interface ByteFetcher {
        /**
         * Fetches one URL and returns the raw bytes of the response.
         *
         * @param url the absolute URL
         * @return the response body
         */
        byte[] get(String url);
    }

    /**
     * Resolves one asset version: the catalog item names the latest public version when none is asked for,
     * and the version endpoint names the package.
     *
     * @param assetId the asset id
     * @param version the version, empty for the latest public version
     * @return the detail
     */
    public AssetDetail queryAsset(String assetId, String version) {
        String wanted = assetId == null ? "" : assetId.strip();
        if (wanted.isEmpty()) {
            throw new HubException("asset_id is required");
        }
        String catalog = jsonFetcher.get("/api/v1/plugins?asset_id=" + encode(wanted) + "&page=1&page_size=100");
        Map<String, Object> item = null;
        try {
            Map<String, Object> page = data(catalog);
            if (page.get("items") instanceof java.util.List<?> items) {
                for (Object candidate : items) {
                    if (candidate instanceof Map<?, ?> values && wanted.equals(text(values.get("asset_id")))) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> found = (Map<String, Object>) values;
                        item = found;
                        break;
                    }
                }
            }
        } catch (IOException error) {
            throw new HubException("Hub catalog response is malformed");
        }
        if (item == null) {
            throw new HubException("Hub asset not found: " + wanted);
        }
        String resolvedVersion = version == null || version.isBlank() ? text(item.get("public_latest_version"))
                : version.strip();
        if (resolvedVersion.isEmpty()) {
            throw new HubException("Hub asset has no public version: " + wanted);
        }
        String detailBody = jsonFetcher.get("/api/v1/plugins/" + encode(wanted) + "/versions/"
                + encode(resolvedVersion));
        try {
            Map<String, Object> detail = data(detailBody);
            String detailVersion = text(detail.get("version"));
            if (!resolvedVersion.equals(detailVersion)) {
                throw new HubException("Hub version identity mismatch");
            }
            String packageName = !text(detail.get("name")).isEmpty() ? text(detail.get("name"))
                    : text(item.get("name"));
            String displayName = !text(detail.get("display_name")).isEmpty() ? text(detail.get("display_name"))
                    : text(item.get("display_name"));
            long updateTime = longValue(detail.get("update_time"));
            if (updateTime <= 0) {
                updateTime = longValue(item.get("update_time"));
            }
            return new AssetDetail(wanted, resolvedVersion, packageName.isEmpty() ? wanted : packageName,
                    displayName.isEmpty() ? packageName : displayName, Math.max(0, updateTime));
        } catch (IOException error) {
            throw new HubException("Hub version response is malformed");
        }
    }

    /**
     * Resolves the download of one asset version.
     *
     * @param assetId the asset id
     * @param version the version
     * @return the download information
     */
    public Download resolveDownload(String assetId, String version) {
        String body = jsonFetcher.get("/api/v1/artifacts/" + encode(assetId) + "?is_cli_download=false"
                + (version == null || version.isBlank() ? "" : "&version=" + encode(version)));
        try {
            Map<String, Object> artifact = data(body);
            String returnedStatus = text(artifact.get("asset_id"));
            String returnedVersion = text(artifact.get("version"));
            if (!assetId.equals(returnedStatus) || (version != null && !version.isBlank()
                    && !version.equals(returnedVersion))) {
                throw new HubException("Hub artifact identity mismatch");
            }
            String url = text(artifact.get("download_url"));
            if (url.isEmpty()) {
                throw new HubException("Hub artifact has no download_url");
            }
            return new Download(assetId, returnedVersion, url,
                    text(artifact.get("checksum_sha256")).toLowerCase(java.util.Locale.ROOT),
                    text(artifact.get("name")));
        } catch (IOException error) {
            throw new HubException("Hub artifact response is malformed");
        }
    }

    /**
     * Reads an answer; the hub wraps it in {@code data}, a hub without that envelope answers the object itself.
     *
     * @param body the JSON text of the answer
     * @return the object inside {@code data}, or the whole answer when {@code data} holds no object
     * @throws IOException when the text is not a JSON object
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(String body) throws IOException {
        Map<String, Object> answer = JSON.readValue(body, new TypeReference<Map<String, Object>>() { });
        return answer.get("data") instanceof Map<?, ?> data ? (Map<String, Object>) data : answer;
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? 0 : Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    /**
     * Returns the byte fetcher, shared with the downloader.
     *
     * @return the byte fetcher, shared with the downloader
     */
    public ByteFetcher byteFetcher() {
        return byteFetcher;
    }

    /**
     * Returns the settings the client runs with.
     *
     * @return the settings the client runs with
     */
    public HubSettings settings() {
        return settings;
    }

    private static HttpClient http(HubSettings settings) {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(settings.timeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if (!settings.isVerifySsl()) {
            builder.sslContext(trustAll());
        }
        return builder.build();
    }

    private static HttpResponse<byte[]> get(HttpClient http, HubSettings settings,
            Map<String, String> headers, String url) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(settings.timeout())
                .GET();
        headers.forEach(request::header);
        try {
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new HubException("Hub request failed: HTTP " + response.statusCode() + " "
                        + url.split("\\?", 2)[0]);
            }
            return response;
        } catch (IOException error) {
            throw new HubException("Hub request failed: " + error.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new HubException("Hub request interrupted");
        }
    }

    /**
     * Reads a package under the rules of a download: allowed hosts, size and one deadline for the whole body.
     *
     * @param settings the Hub settings with the allowed hosts, the timeout and the certificate check
     * @param url the address of the package
     * @return the bytes of the package
     */
    private static byte[] download(HubSettings settings, String url) {
        Duration timeout = settings.timeout().compareTo(HubSettings.DEFAULT_TIMEOUT) < 0 ? HubSettings.DEFAULT_TIMEOUT
                : settings.timeout();
        // Plain HTTP is a matter of the host list here, as in HubPackageDownloader#assertHostAllowed.
        ArtifactDownloads.Policy policy = new ArtifactDownloads.Policy(settings.allowedDownloadHosts(),
                HubPackageDownloader.MAX_DOWNLOAD_BYTES, timeout, true, settings.isVerifySsl());
        Path directory = null;
        try {
            directory = Files.createTempDirectory("hub-package-");
            return Files.readAllBytes(new ArtifactDownloads().download(url, Map.of(), "", policy, directory));
        } catch (HubFailure error) {
            throw new HubException(error.getMessage());
        } catch (IOException error) {
            throw new HubException("Hub package cannot be stored: " + error.getClass().getSimpleName());
        } finally {
            delete(directory);
        }
    }

    private static void delete(Path directory) {
        if (directory == null) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        } catch (IOException error) {
            LOG.warn("A temporary directory of a hub package remains directory={}", directory, error);
        }
    }

    private static byte[] bytes(HttpResponse<byte[]> response) {
        return response.body();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static SSLContext trustAll() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, new SecureRandom());
            return context;
        } catch (Exception error) {
            throw new IllegalStateException("TLS context cannot be created", error);
        }
    }
}
