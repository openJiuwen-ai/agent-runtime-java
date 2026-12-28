/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Reads one directory of a GitHub repository with the contents interface and packs it as an uploaded skill package, so
 * that the same checks apply to both.
 *
 * <p>Ported from {@code downloader.py} of the package {@code skillnet-ai} (code repository,
 * <a href="https://github.com/zjunlp/SkillNet">zjunlp/SkillNet</a>, unverified). Unlike there a file that cannot be
 * read fails the installation, and the token is sent to the hosts of GitHub only.
 *
 * @since 2026-12-28
 */
final class SkillNetRepository {
    private static final Pattern ADDRESS = Pattern.compile(
            "(?i:https?://(?:www\\.)?github\\.com)/([^/?#]+)/([^/?#]+)/(?:tree|blob)/([^/?#]+)"
                    + "(?:/([^?#]*))?(?:[?#].*)?");
    private static final String API_HOST = "api.github.com";
    private static final String RAW_HOST = "raw.githubusercontent.com";
    private static final long MAX_LISTING_BYTES = 8L * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;
    private static final int MAX_FILES = 1000;

    /**
     * GitHub returns at most this many entries of a directory and does not say that it left some out, see
     * <a href="https://docs.github.com/en/rest/repos/contents">Repository contents</a> (product documentation).
     */
    private static final int MAX_LISTING = 1000;
    private static final int MAX_DIRECTORIES = 200;
    private static final int MAX_DEPTH = 20;

    /** The WebUI stops asking for the state after this time. */
    private static final Duration MAX_DURATION = Duration.ofMinutes(15);

    private final OnlineTransport transport;
    private final Function<String, String> environment;
    private final Duration retryDelay;
    private final boolean isTokenUsed;

    /**
     * Creates the access.
     *
     * @param transport sends the requests
     * @param environment environment lookup
     * @param retryDelay time before the second attempt of a request, doubled for each further one
     */
    SkillNetRepository(OnlineTransport transport, Function<String, String> environment, Duration retryDelay) {
        this(transport, environment, retryDelay, true);
    }

    private SkillNetRepository(OnlineTransport transport, Function<String, String> environment, Duration retryDelay,
            boolean isTokenUsed) {
        this.transport = transport;
        this.environment = environment;
        this.retryDelay = retryDelay;
        this.isTokenUsed = isTokenUsed;
    }

    /**
     * Returns the same access without the token of the operator. GitHub then answers for a private repository as for
     * one that does not exist.
     *
     * @return an access to public repositories
     */
    SkillNetRepository withoutToken() {
        return new SkillNetRepository(transport, environment, retryDelay, false);
    }

    /**
     * Downloads a directory.
     *
     * @param address address of the directory on the pages of GitHub
     * @param workDirectory directory of this installation
     * @return a zip file with the content of the directory
     * @throws IOException when a file cannot be written
     * @throws SkillNetFailure when the address is wrong or not everything can be read
     */
    Path download(String address, Path workDirectory) throws IOException {
        Place place = parse(address).orElseThrow(SkillNetRepository::empty);
        long deadline = System.nanoTime() + MAX_DURATION.toNanos();
        List<String> files = list(place, deadline);
        if (files.isEmpty()) {
            throw empty();
        }
        Path archive = workDirectory.resolve("repository.zip");
        long total = 0L;
        try (OutputStream output = Files.newOutputStream(archive); ZipOutputStream zip = new ZipOutputStream(output)) {
            for (String path : files) {
                Path file = read(place, path, workDirectory, deadline);
                total += Files.size(file);
                if (total > MAX_TOTAL_BYTES) {
                    throw limit("总大小 " + MAX_TOTAL_BYTES / 1024 / 1024 + " MB");
                }
                zip.putNextEntry(new ZipEntry(place.relative(path)));
                Files.copy(file, zip);
                zip.closeEntry();
                Files.delete(file);
            }
        }
        return archive;
    }

    /**
     * Lists all files below the place; their paths start at the root of the repository.
     *
     * @param place directory or file to list
     * @param deadline latest time for a request on the clock of {@link System#nanoTime()}
     * @return the paths of the files, empty when there are none
     */
    private List<String> list(Place place, long deadline) {
        List<String> files = new ArrayList<>();
        Deque<String> directories = new ArrayDeque<>(List.of(place.path()));
        int known = 1;
        while (!directories.isEmpty()) {
            Object answer = contents(place, directories.remove(), deadline);
            if (answer instanceof List<?> list && list.size() >= MAX_LISTING) {
                throw limit("单个目录少于 " + MAX_LISTING + " 项");
            }
            // A single file is answered as an object and not as a list.
            for (Object element : answer instanceof List<?> entries ? entries : List.of(answer)) {
                if (!(element instanceof Map<?, ?> entry) || !(entry.get("path") instanceof String path)) {
                    throw empty();
                }
                boolean isDirectory = "dir".equals(entry.get("type"));
                // Links and submodules are left out, as in Python.
                if (!isDirectory && !"file".equals(entry.get("type"))) {
                    continue;
                }
                if (!place.holds(path)) {
                    throw incomplete();
                }
                if (place.relative(path).split("/").length > MAX_DEPTH) {
                    throw limit("目录深度 " + MAX_DEPTH);
                }
                if (isDirectory) {
                    directories.add(path);
                    known++;
                } else {
                    files.add(path);
                }
                if (files.size() > MAX_FILES || known > MAX_DIRECTORIES) {
                    throw limit("文件数 " + MAX_FILES + "，目录数 " + MAX_DIRECTORIES);
                }
            }
        }
        return files;
    }

    private Object contents(Place place, String path, long deadline) {
        String url = "https://" + API_HOST + "/repos/" + encode(place.owner(), place.repository()) + "/contents/"
                + encode(path.split("/")) + "?ref=" + OnlineParams.encode(place.reference());
        try {
            return retry(() -> transport.json(url, headers(), policy(API_HOST, MAX_LISTING_BYTES, false)), deadline);
        } catch (HubFailure error) {
            throw gitHubFailure(error);
        }
    }

    private static SkillNetFailure gitHubFailure(HubFailure error) {
        boolean isRefused = HubFailure.REJECTED.equals(error.code()) || HubFailure.NOT_FOUND.equals(error.code());
        int status = isRefused ? error.status() : 0;
        if (status == 0 && !HubFailure.UNAVAILABLE.equals(error.code())) {
            // The answer cannot be read or is refused; Python treats it like an empty directory.
            return empty();
        }
        String detail = "GitHub API Error [" + status + "]";
        return switch (status) {
            case 0 -> new SkillNetFailure("githubNetwork", detail, null);
            case 401 -> new SkillNetFailure("githubUnauthorized", detail, null);
            case 403 -> new SkillNetFailure("githubRateLimited", detail, null);
            case 404 -> new SkillNetFailure("githubNotFound", detail, null);
            default -> new SkillNetFailure("githubApiError", detail,
                    Map.of("status", Integer.toString(status), "message", error.getMessage()));
        };
    }

    private Path read(Place place, String path, Path directory, long deadline) {
        String url = "https://" + RAW_HOST + "/" + encode(place.owner(), place.repository(), place.reference()) + "/"
                + encode(path.split("/"));
        String mirror = variable("GITHUB_MIRROR");
        try {
            if (mirror.isEmpty()) {
                return retry(() -> transport.file(url, headers(), policy(RAW_HOST, MAX_FILE_BYTES, false), directory),
                        deadline);
            }
            // The operator chose the mirror; it gets the public address only and never the token.
            URI host = URI.create(mirror);
            String mirrored = (mirror.endsWith("/") ? mirror : mirror + "/") + url;
            return retry(() -> transport.file(mirrored, Map.of(), policy(String.valueOf(host.getHost()),
                    MAX_FILE_BYTES, "http".equalsIgnoreCase(host.getScheme())), directory), deadline);
        } catch (HubFailure error) {
            throw HubFailure.TOO_LARGE.equals(error.code())
                    ? limit("单文件 " + MAX_FILE_BYTES / 1024 / 1024 + " MB") : incomplete();
        }
    }

    private Map<String, String> headers() {
        String token = isTokenUsed ? variable("GITHUB_TOKEN") : "";
        return token.isEmpty() ? Map.of("Accept", "application/vnd.github.v3+json")
                : Map.of("Accept", "application/vnd.github.v3+json", "Authorization", "token " + token);
    }

    private ArtifactDownloads.Policy policy(String host, long maxBytes, boolean isInsecureHttpAllowed) {
        return new ArtifactDownloads.Policy(List.of(host), maxBytes,
                Duration.ofSeconds(positive("SKILLNET_DOWNLOAD_TIMEOUT", 60)), isInsecureHttpAllowed, true);
    }

    private long positive(String name, long fallback) {
        long value = OnlineParams.integer(variable(name)).orElse(fallback);
        return value > 0 ? value : fallback;
    }

    private String variable(String name) {
        String value = environment.apply(name);
        return value == null ? "" : value.strip();
    }

    /**
     * Repeats a request that got no answer.
     *
     * @param <T> type of the answer
     * @param request sends the request and returns its answer
     * @param deadline latest time for a further attempt on the clock of {@link System#nanoTime()}
     * @return the answer of the first attempt that got one
     */
    private <T> T retry(Supplier<T> request, long deadline) {
        long attempts = positive("SKILLNET_MAX_RETRIES", 3);
        long delay = retryDelay.toMillis();
        for (long attempt = 1; true; attempt++) {
            if (System.nanoTime() - deadline > 0 || Thread.currentThread().isInterrupted()) {
                throw incomplete();
            }
            try {
                return request.get();
            } catch (HubFailure error) {
                if (attempt >= attempts || !HubFailure.UNAVAILABLE.equals(error.code())) {
                    throw error;
                }
            }
            pause(delay);
            delay *= 2;
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            // The server stops; the next attempt sees the flag.
            Thread.currentThread().interrupt();
        }
    }

    private static Optional<Place> parse(String address) {
        Matcher matcher = ADDRESS.matcher(address);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            String path = matcher.group(4) == null ? "" : Stream.of(matcher.group(4).split("/"))
                    .filter(segment -> !segment.isEmpty()).map(SkillNetRepository::decode)
                    .collect(Collectors.joining("/"));
            Place place = new Place(decode(matcher.group(1)), decode(matcher.group(2)), decode(matcher.group(3)),
                    path);
            return Stream.of(place.owner(), place.repository(), place.reference(), "x/" + path)
                    .flatMap(text -> Stream.of(text.split("/"))).anyMatch(segment -> segment.matches("\\.*"))
                    ? Optional.empty() : Optional.of(place);
        } catch (IllegalArgumentException ignored) {
            // A wrong escape sequence; the address names nothing.
            return Optional.empty();
        }
    }

    private static String decode(String segment) {
        return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String encode(String... segments) {
        return Stream.of(segments).map(OnlineParams::encode).collect(Collectors.joining("/"));
    }

    private static SkillNetFailure empty() {
        return new SkillNetFailure("emptyDownloadResult", "", Map.of("hint", ""));
    }

    private static SkillNetFailure incomplete() {
        return new SkillNetFailure("downloadFailed", "下载失败，请重试。", null);
    }

    private static SkillNetFailure limit(String what) {
        return new SkillNetFailure(null, "技能目录超过下载限制（" + what + "）", null);
    }

    /**
     * A directory or file of a repository.
     *
     * @param owner owner of the repository
     * @param repository name of the repository
     * @param reference branch, tag or commit
     * @param path path from the root of the repository, empty for the root
     */
    private record Place(String owner, String repository, String reference, String path) {
        /**
         * The answer of GitHub decides which files are read, so it must stay inside the place.
         *
         * @param other path from the root of the repository
         * @return true for the place itself and everything below it
         */
        boolean holds(String other) {
            return other.equals(path) || path.isEmpty() || other.startsWith(path + "/");
        }

        String relative(String other) {
            if (other.equals(path)) {
                return other.substring(other.lastIndexOf('/') + 1);
            }
            return path.isEmpty() ? other : other.substring(path.length() + 1);
        }
    }
}
