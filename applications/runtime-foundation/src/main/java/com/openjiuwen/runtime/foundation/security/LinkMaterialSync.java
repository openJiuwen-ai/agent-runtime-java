/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Port of foundation/security/link_material_sync.py.
 *
 * <p>Small secret-to-private-volume bridge for non-root AgentServers. Executed in an init/helper
 * container with the SAME image UID/GID as the agent. Only the helper mounts the source Secret; the
 * agent sees a read-only private copy, other sidecars see neither. No fsGroup/chown of unrelated
 * PVC/NFS data.
 *
 * <p>The helper container runs the original stdlib-only Python script ({@code python -c <script>}).
 * That script is shipped verbatim as a class-path resource and returned by {@link #helperCode()};
 * the Java functions below are a faithful port for Java-side tooling and tests.
 *
 * @since 2026-12-18
 */
public final class LinkMaterialSync {
    /** Files copied from the Secret, in digest order. */
    public static final List<String> FILES = List.of("profile.json", "ca.crt", "tls.crt", "tls.key");

    private static final Logger LOG = LoggerFactory.getLogger(LinkMaterialSync.class);
    private static final String HELPER_RESOURCE = "link_material_sync.py";
    private static final String SOURCE = "/run/link-source";
    private static final String DESTINATION = "/run/link-owned/private";
    private static final long INTERVAL_MILLIS = 500L;
    private static final int DIGEST_HEX_LENGTH = 64;

    private LinkMaterialSync() {
    }

    /**
     * Source of the Python helper script ({@code Path(link_material_sync.__file__).read_text()}).
     *
     * @return script text
     * @throws UncheckedIOException when the resource is missing
     */
    public static String helperCode() {
        try (InputStream in = LinkMaterialSync.class.getResourceAsStream(HELPER_RESOURCE)) {
            if (in == null) {
                throw new UncheckedIOException(new IOException("missing resource " + HELPER_RESOURCE));
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
    }

    /**
     * Copies one coherent Secret generation into a private generation directory and swaps the
     * {@code identity} symlink to it.
     *
     * @param source mounted Secret directory (Kubernetes AtomicWriter layout with {@code ..data})
     * @param destination private volume directory
     * @return {@code true} when a new generation was published
     * @throws IOException on I/O failures
     */
    public static boolean synchronize(Path source, Path destination) throws IOException {
        // Resolve the Kubernetes atomic-writer directory ONCE so all four files belong to the same
        // generation. Never print private file contents.
        Path snapshot = source.resolve("..data").toRealPath();
        Map<String, byte[]> data = new LinkedHashMap<>();
        for (String name : FILES) {
            data.put(name, Files.readAllBytes(snapshot.resolve(name)));
        }
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (String name : FILES) {
            joined.writeBytes(data.get(name));
        }
        String digest = sha256(joined.toByteArray());
        createDestination(destination);
        Path current = destination.resolve("identity");
        if (PyCompat.isSymlink(current)) {
            Path target = Files.readSymbolicLink(current).getFileName();
            if (target != null && digest.equals(target.toString())) {
                return false;
            }
        }
        Path generation = destination.resolve(digest);
        Path previous = PyCompat.isSymlink(current) ? PyCompat.resolve(current) : null;
        if (!PyCompat.exists(generation)) {
            Path staging = Files.createTempDirectory(destination, ".material-");
            try {
                for (Map.Entry<String, byte[]> entry : data.entrySet()) {
                    LinkCertificateBundle.writeExclusive(staging.resolve(entry.getKey()), entry.getValue(),
                            "r--------");
                }
                Files.move(staging, generation, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                if (PyCompat.exists(staging)) {
                    PyCompat.rmtree(staging);
                }
            }
        }
        Path temporary = destination.resolve(".identity-next");
        if (PyCompat.isSymlink(temporary)) {
            Files.delete(temporary);
        }
        Files.createSymbolicLink(temporary, Paths.get(generation.getFileName().toString()));
        Files.move(temporary, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // Retain the immediately previous generation for readers already resolving paths during the
        // swap. Only owned generation directories are collected.
        Set<Path> keep = new HashSet<>();
        keep.add(generation);
        if (previous != null) {
            keep.add(previous);
        }
        List<Path> children = new ArrayList<>();
        try (Stream<Path> listing = Files.list(destination)) {
            listing.forEach(children::add);
        }
        for (Path child : children) {
            if (keep.contains(child) || PyCompat.isSymlink(child)) {
                continue;
            }
            if (PyCompat.isDir(child) && isGeneration(child.getFileName().toString())) {
                PyCompat.rmtree(child);
            }
        }
        return true;
    }

    private static void createDestination(Path destination) throws IOException {
        if (PyCompat.isDir(destination)) {
            return;
        }
        Path parent = destination.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            LinkCertificateBundle.createPrivateDirectory(destination);
        } catch (java.nio.file.FileAlreadyExistsException exc) {
            if (!PyCompat.isDir(destination)) {
                throw exc;
            }
        }
    }

    private static boolean isGeneration(String name) {
        if (name.length() != DIGEST_HEX_LENGTH) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            if ("0123456789abcdef".indexOf(name.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }

    /**
     * A failed refresh must not silently preserve stale authorization forever.
     *
     * @param destination private volume directory
     * @throws IOException when the link cannot be removed
     */
    public static void invalidate(Path destination) throws IOException {
        Path current = destination.resolve("identity");
        if (PyCompat.isSymlink(current)) {
            Files.delete(current);
        }
    }

    /**
     * Runs one synchronization round; on failure invalidates the identity.
     *
     * @return {@code true} on success
     */
    static boolean runOnce() {
        try {
            synchronize(Paths.get(SOURCE), Paths.get(DESTINATION));
            return true;
        } catch (IOException | RuntimeException exc) {
            // Mirrors Python "except Exception": only the exception type is logged, never contents.
            LOG.error("link material sync failed: {}", exc.getClass().getSimpleName());
            try {
                invalidate(Paths.get(DESTINATION));
            } catch (IOException cleanup) {
                LOG.error("link material invalidation failed: {}", cleanup.getClass().getSimpleName());
            }
            return false;
        }
    }

    /**
     * Command-line entry: {@code --once} synchronizes once (exit 1 on failure), otherwise loops every 0.5 s.
     *
     * @param args command-line arguments
     * @throws InterruptedException when interrupted while sleeping
     */
    public static void main(String[] args) throws InterruptedException {
        boolean once = List.of(args).contains("--once");
        while (true) {
            boolean ok = runOnce();
            // No plaintext/default identity fallback. Init must not report ready.
            if (once) {
                if (!ok) {
                    // The exit status is the only signal an init container has; System.exit is required.
                    System.exit(1);
                }
                return;
            }
            Thread.sleep(INTERVAL_MILLIS);
        }
    }
}
