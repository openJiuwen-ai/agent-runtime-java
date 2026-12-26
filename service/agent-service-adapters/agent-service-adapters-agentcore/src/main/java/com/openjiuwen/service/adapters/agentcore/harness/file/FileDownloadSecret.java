/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.file;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * The secret that signs download tokens, shared with the Python WebUI through the environment or a file.
 *
 * <p>The file is read for every token and not cached: the Python processes may create or rotate it at any time, and a
 * token signed with an outdated secret is refused by them.
 *
 * @since 2026-12-23
 */
final class FileDownloadSecret {

    private static final Logger log = LoggerFactory.getLogger(FileDownloadSecret.class);

    private static final String SECRET_ENVIRONMENT = "JIUWENSWARM_FILE_DOWNLOAD_SECRET";

    private static final String WORKSPACE_ENVIRONMENT = "JIUWENSWARM_WORKSPACE";

    private static final String DATA_DIRECTORY_ENVIRONMENT = "JIUWENSWARM_DATA_DIR";

    private static final String FILE_NAME = ".file_download_secret";

    private static final String VAULT_REFERENCE_PREFIX = "sg://";

    private static final int MIN_SECRET_CHARS = 32;

    private static final int MAX_FILE_CHARS = 4096;

    private static final int MAX_UTF8_BYTES_PER_CHAR = 4;

    private static final int GENERATED_SECRET_BYTES = 32;

    /** A file lock is held by the whole JVM, so threads need their own exclusion before they take it. */
    private static final Object CREATION_MONITOR = new Object();

    private final Path configDirectory;

    private final Function<String, String> environment;

    private final AtomicBoolean unusableReported = new AtomicBoolean();

    FileDownloadSecret(Path configDirectory, Function<String, String> environment) {
        this.configDirectory = configDirectory;
        this.environment = environment;
    }

    /**
     * Looks the secret up without creating one.
     *
     * @return the secret, empty when none exists or it is not usable
     */
    Optional<String> find() {
        try {
            return fromEnvironment().or(() -> scan(locations()).secret());
        } catch (InvalidPathException invalid) {
            reportUnusable("a directory variable is not a valid path");
            return Optional.empty();
        }
    }

    /**
     * Looks the secret up and creates the shared file when no secret exists.
     *
     * @return the secret, empty when it is not usable or the file cannot be created
     */
    Optional<String> findOrCreate() {
        Optional<String> configured = fromEnvironment();
        if (configured.isPresent()) {
            return configured;
        }
        try {
            Locations locations = locations();
            Scan scan = scan(locations);
            return scan.isCreationAllowed() ? create(locations) : scan.secret();
        } catch (InvalidPathException invalid) {
            reportUnusable("a directory variable is not a valid path");
            return Optional.empty();
        } catch (IOException failure) {
            if (unusableReported.compareAndSet(false, true)) {
                log.warn("The file download secret cannot be created, files are delivered without a token", failure);
            }
            return Optional.empty();
        }
    }

    private Optional<String> fromEnvironment() {
        return Optional.ofNullable(environment.apply(SECRET_ENVIRONMENT)).filter(FileDownloadSecret::isLongEnough);
    }

    /**
     * Lists the secret files in the order of the Python product. A workspace variable excludes every other place. The
     * configured directory counts only when no variable names a directory.
     *
     * @return the secret files in the order of the Python product
     */
    private Locations locations() {
        String workspace = environment.apply(WORKSPACE_ENVIRONMENT);
        if (workspace != null && !workspace.isEmpty()) {
            Path file = secretFile(Path.of(workspace, "config"));
            return new Locations(List.of(file), file);
        }
        Set<Path> candidates = new LinkedHashSet<>();
        Path homeFile = secretFile(home().resolve(".jiuwenswarm").resolve("config"));
        String dataDirectory = environment.apply(DATA_DIRECTORY_ENVIRONMENT);
        Path target;
        if (dataDirectory != null && !dataDirectory.isEmpty()) {
            target = secretFile(Path.of(dataDirectory, "config"));
            candidates.add(target);
            candidates.add(homeFile);
        } else {
            target = secretFile(configDirectory);
            candidates.add(homeFile);
            candidates.add(target);
        }
        return new Locations(List.copyOf(candidates), target);
    }

    private static Path secretFile(Path directory) {
        return directory.toAbsolutePath().normalize().resolve(FILE_NAME);
    }

    /**
     * The home directory as Python's {@code Path.home()} finds it: the variable first, then the account.
     *
     * @return the home directory, as Python's {@code Path.home()} finds it
     */
    private Path home() {
        String value = environment.apply(File.separatorChar == '\\' ? "USERPROFILE" : "HOME");
        return Path.of(value == null || value.isEmpty() ? System.getProperty("user.home") : value);
    }

    private Scan scan(Locations locations) {
        boolean isTargetReadable = true;
        for (Path file : locations.candidates()) {
            Content content = read(file);
            switch (content.state()) {
                case USABLE -> {
                    return new Scan(Optional.of(content.secret()), false);
                }
                case VAULT_REFERENCE -> {
                    // A new secret next to the reference would invalidate every link the Python product has issued.
                    reportUnusable("it is a vault reference, which only the Python product can resolve; set "
                            + SECRET_ENVIRONMENT + " for all processes");
                    return new Scan(Optional.empty(), false);
                }
                case UNREADABLE -> {
                    reportUnusable("the secret file cannot be read");
                    isTargetReadable &= !file.equals(locations.target());
                }
                default -> log.debug("No usable file download secret in {}", file);
            }
        }
        return new Scan(Optional.empty(), isTargetReadable);
    }

    private static Content read(Path file) {
        byte[] bytes;
        try (InputStream input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_FILE_CHARS * MAX_UTF8_BYTES_PER_CHAR + 1);
        } catch (NoSuchFileException missing) {
            return new Content(State.MISSING, "");
        } catch (IOException failure) {
            return new Content(State.UNREADABLE, "");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            return new Content(State.INVALID, "");
        }
        if (text.codePointCount(0, text.length()) > MAX_FILE_CHARS) {
            return new Content(State.INVALID, "");
        }
        String value = text.strip();
        if (value.startsWith(VAULT_REFERENCE_PREFIX)) {
            return new Content(State.VAULT_REFERENCE, "");
        }
        return isLongEnough(value) ? new Content(State.USABLE, value) : new Content(State.INVALID, "");
    }

    private Optional<String> create(Locations locations) throws IOException {
        Path target = locations.target();
        Path directory = target.getParent();
        if (!Files.isDirectory(directory)) {
            Files.createDirectories(directory);
        }
        synchronized (CREATION_MONITOR) {
            try (FileChannel channel = FileChannel.open(target.resolveSibling(FILE_NAME + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                Scan current = scan(locations);
                if (!current.isCreationAllowed()) {
                    return current.secret();
                }
                write(target);
                // Whatever the file holds now is what the other processes see, also when one of them was faster.
                return scan(locations).secret();
            }
        }
    }

    private static void write(Path target) throws IOException {
        byte[] random = new byte[GENERATED_SECRET_BYTES];
        new SecureRandom().nextBytes(random);
        // The temporary file is created with owner-only permissions, and the target appears with its full content.
        Path temporary = Files.createTempFile(target.getParent(), FILE_NAME, ".tmp");
        try {
            Files.writeString(temporary, HexFormat.of().formatHex(random), StandardCharsets.UTF_8);
            if (read(target).state() == State.INVALID) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } else {
                publish(temporary, target);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Gives a complete file its final name unless that name is taken. A link is used because a rename would replace a
     * file that a Python process created meanwhile; its lock and the Java lock do not exclude each other on POSIX.
     *
     * @param temporary the complete file waiting for its final name
     * @param target the final name of the file
     * @throws IOException when the link cannot be created
     */
    private static void publish(Path temporary, Path target) throws IOException {
        try {
            Files.createLink(target, temporary);
        } catch (FileAlreadyExistsException taken) {
            log.debug("Another process created the file download secret first");
        } catch (UnsupportedOperationException | IOException unsupported) {
            log.debug("The file system has no hard links, the file download secret is renamed", unsupported);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    private void reportUnusable(String reason) {
        if (unusableReported.compareAndSet(false, true)) {
            log.warn("The file download secret is not usable, files are delivered without a token: {}", reason);
        }
    }

    private static boolean isLongEnough(String value) {
        return value.codePointCount(0, value.length()) >= MIN_SECRET_CHARS;
    }

    private enum State {
        USABLE,
        MISSING,
        INVALID,
        UNREADABLE,
        VAULT_REFERENCE
    }

    private record Content(State state, String secret) {
    }

    private record Locations(List<Path> candidates, Path target) {
    }

    private record Scan(Optional<String> secret, boolean isCreationAllowed) {
    }
}
