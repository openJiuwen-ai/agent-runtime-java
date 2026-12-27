/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Downloads a Hub package archive and extracts it with the bounds of the Python
 * {@code HubPackageDownloader}: the download host must be whitelisted, the archive is checked against its
 * SHA-256, and extraction refuses paths that leave the destination, duplicate entries, too many entries, a
 * file above the per-file limit, a total above the total limit, or a path nested too deeply.
 *
 * @since 2026-12-23
 */
public final class HubPackageDownloader {
    /** Most bytes a package archive may take. */
    public static final long MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024;

    /** Most bytes an archive may unpack to. */
    public static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 512L * 1024 * 1024;

    /** Most bytes one unpacked file may take. */
    public static final long MAX_SINGLE_FILE_BYTES = 64L * 1024 * 1024;

    /** Most entries an archive may have. */
    public static final int MAX_FILE_COUNT = 10_000;

    /** Deepest path an archive entry may have. */
    public static final int MAX_PATH_DEPTH = 32;

    private final HubSettings settings;
    private final HubClient.ByteFetcher fetcher;

    /**
     * Creates the downloader.
     *
     * @param settings the Hub settings, for the host whitelist
     * @param fetcher the byte fetcher of the Hub client
     */
    public HubPackageDownloader(HubSettings settings, HubClient.ByteFetcher fetcher) {
        this.settings = settings;
        this.fetcher = fetcher;
    }

    /**
     * Downloads and validates one artifact.
     *
     * @param download the download information
     * @return the archive bytes
     * @throws HubClient.HubException when the host is not whitelisted, the transfer fails, the archive is too
     *                                large or the checksum does not match
     */
    public byte[] download(HubClient.Download download) {
        assertHostAllowed(download.downloadUrl());
        byte[] body = fetcher.get(download.downloadUrl());
        if (body.length > MAX_DOWNLOAD_BYTES) {
            throw new HubClient.HubException("Hub package archive is larger than the limit");
        }
        String expected = download.checksumSha256() == null ? "" : download.checksumSha256().strip()
                .toLowerCase(Locale.ROOT);
        if (!expected.isEmpty()) {
            String actual;
            try {
                actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            } catch (Exception error) {
                throw new HubClient.HubException("Hub package checksum cannot be computed");
            }
            if (!actual.equals(expected)) {
                throw new HubClient.HubException("Hub package checksum mismatch");
            }
        }
        return body;
    }

    /**
     * Refuses a download URL outside the configured host whitelist, matching the Python host rules.
     *
     * @param url the download URL to check
     */
    public void assertHostAllowed(String url) {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url.strip());
        } catch (IllegalArgumentException error) {
            throw new HubClient.HubException("Hub download_url is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new HubClient.HubException("Hub download_url must use HTTP or HTTPS");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
            throw new HubClient.HubException("Hub download_url has no host");
        }
        for (String rule : settings.allowedDownloadHosts()) {
            if (hostMatches(host, rule.toLowerCase(Locale.ROOT))) {
                return;
            }
        }
        throw new HubClient.HubException("Hub download_url host is not allowed: " + host);
    }

    private static boolean hostMatches(String host, String rule) {
        if (rule.startsWith(".")) {
            return host.endsWith(rule);
        }
        String[] hostParts = host.split("\\.");
        String[] ruleParts = rule.split("\\.");
        if (hostParts.length != ruleParts.length) {
            return false;
        }
        for (int index = 0; index < hostParts.length; index++) {
            if (!ruleParts[index].equals("*") && !ruleParts[index].equals(hostParts[index])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Extracts an archive into a directory, refusing every entry that breaks the bounds.
     *
     * @param archive the zip bytes
     * @param destination the empty directory the archive goes into
     * @throws HubClient.HubException when the archive is malformed or breaks a bound
     */
    public void extract(byte[] archive, Path destination) {
        Path root = destination.toAbsolutePath().normalize();
        Path temporary = null;
        try {
            Files.createDirectories(root);
            temporary = Files.createTempFile("hub-package-", ".zip");
            Files.write(temporary, archive, StandardOpenOption.TRUNCATE_EXISTING);
            try (ZipFile zip = new ZipFile(temporary.toFile())) {
                Set<String> seen = new HashSet<>();
                long total = 0;
                int count = 0;
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName() == null ? "" : entry.getName().replace('\\', '/');
                    validateName(name, seen);
                    count++;
                    if (count > MAX_FILE_COUNT) {
                        throw new HubClient.HubException("Hub package has too many files");
                    }
                    Path target = root.resolve(name).normalize();
                    if (!target.startsWith(root)) {
                        throw new HubClient.HubException("Hub package entry escapes the destination");
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(target);
                        continue;
                    }
                    long size;
                    try (InputStream input = zip.getInputStream(entry)) {
                        Files.createDirectories(target.getParent());
                        size = copyBounded(input, target);
                    }
                    total += size;
                    if (total > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        throw new HubClient.HubException("Hub package unpacks larger than the limit");
                    }
                }
            }
        } catch (IOException error) {
            throw new HubClient.HubException("Hub package archive cannot be extracted: " + error.getMessage());
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // A temporary file that cannot be removed does not change the outcome.
                }
            }
        }
    }

    private static void validateName(String name, Set<String> seen) {
        if (name.isEmpty() || name.startsWith("/") || name.contains("\0") || name.contains(":")) {
            throw new HubClient.HubException("Hub package has an unsafe entry path");
        }
        String[] parts = name.split("/");
        int depth = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                throw new HubClient.HubException("Hub package has an unsafe entry path");
            }
            depth++;
        }
        if (depth == 0 || depth > MAX_PATH_DEPTH) {
            throw new HubClient.HubException("Hub package entry path depth is out of range");
        }
        if (!seen.add(name)) {
            throw new HubClient.HubException("Hub package has duplicate entry paths");
        }
    }

    private static long copyBounded(InputStream input, Path target) throws IOException {
        long size = 0;
        byte[] buffer = new byte[8192];
        try (var output = Files.newOutputStream(target)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                size += read;
                if (size > MAX_SINGLE_FILE_BYTES) {
                    throw new HubClient.HubException("Hub package file is larger than the limit");
                }
                output.write(buffer, 0, read);
            }
        }
        return size;
    }
}
