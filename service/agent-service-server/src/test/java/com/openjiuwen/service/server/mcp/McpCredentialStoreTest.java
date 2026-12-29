/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;

/**
 * Covers the encrypted token files: round trip, secrecy on disk, permissions, and files that must not be trusted.
 *
 * @since 2026-12-23
 */
class McpCredentialStoreTest {
    private static final String SECRET = "tok-\u4e2d-9f8e7d6c";

    @TempDir
    private Path directory;

    @Test
    void save_severalTimes_mergesAndReadsBack() {
        McpCredentialStore store = new McpCredentialStore(directory);

        store.save("a", Map.of("ONE", "1", "TWO", "old"));
        store.save("a", Map.of("TWO", SECRET));

        assertThat(new McpCredentialStore(directory).load("a")).isEqualTo(Map.of("ONE", "1", "TWO", SECRET));
        assertThat(store.load("b")).isEmpty();
    }

    @Test
    void save_sameTokensTwice_encryptsWithAnotherNonce() throws IOException {
        McpCredentialStore store = new McpCredentialStore(directory);
        store.save("a", Map.of("K", SECRET));
        byte[] first = Files.readAllBytes(store.fileOf("a"));

        store.save("a", Map.of("K", SECRET));

        assertThat(Files.readAllBytes(store.fileOf("a"))).isNotEqualTo(first);
    }

    @Test
    void save_files_areOwnerOnlyAndWithoutPlainText() throws IOException {
        new McpCredentialStore(directory).save("a", Map.of("K", SECRET));

        List<Path> files = files();
        assertThat(files).hasSize(2);
        for (Path file : files) {
            assertThat(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).doesNotContain(SECRET);
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())))
                        .isEqualTo("rwx------");
            }
        }
    }

    @Test
    void load_fileOfAnotherServer_isRefused() throws IOException {
        McpCredentialStore store = new McpCredentialStore(directory);
        store.save("trusted", Map.of("K", SECRET));

        Files.copy(store.fileOf("trusted"), store.fileOf("evil"), StandardCopyOption.REPLACE_EXISTING);

        assertThat(store.load("evil")).isEmpty();
        assertThat(store.load("trusted")).containsEntry("K", SECRET);
    }

    @Test
    void load_damagedOrForeignFile_isEmptyAndCanBeReplaced() throws IOException {
        McpCredentialStore store = new McpCredentialStore(directory);
        store.save("a", Map.of("K", SECRET));
        String valid = Files.readString(store.fileOf("a"));
        for (String content : List.of("", "no json", "null", "[]", "{\"K\":\"plain\"}",
                "{\"v\":\"1\",\"salt\":\"AA==\",\"nonce\":\"AA==\",\"ct\":\"AA==\"}",
                "{\"v\":\"java-1\",\"nonce\":\"%%\",\"ct\":\"AA==\"}", "{\"v\":\"java-1\"}",
                valid.replaceFirst("\"ct\":\"....", "\"ct\":\"AAAA"))) {
            Files.writeString(store.fileOf("a"), content);

            assertThat(store.load("a")).as(content).isEmpty();
        }

        store.save("a", Map.of("K", "new"));

        assertThat(store.load("a")).isEqualTo(Map.of("K", "new"));
    }

    @Test
    void load_lostKey_isEmptyAndSaveCreatesANewKey() throws IOException {
        McpCredentialStore store = new McpCredentialStore(directory);
        store.save("a", Map.of("K", SECRET));
        Files.delete(store.fileOf("a").resolveSibling("master.key"));

        assertThat(store.load("a")).isEmpty();
        store.save("a", Map.of("K", "new"));

        assertThat(store.load("a")).isEqualTo(Map.of("K", "new"));
    }

    @Test
    void save_severalProcessesAtOnce_shareOneKey() throws Exception {
        // Given: the lock belongs to one spelling of the directory, so stores behind links act like other processes.
        int processes = 12;
        CountDownLatch start = new CountDownLatch(1);
        List<FutureTask<String>> saves = new ArrayList<>();
        Path shared = Files.createDirectory(directory.resolve("shared"));
        for (int i = 0; i < processes; i++) {
            McpCredentialStore store = new McpCredentialStore(
                    link(directory.resolve("link-" + i), shared));
            String server = "server-" + i;
            FutureTask<String> save = new FutureTask<>(() -> {
                start.await();
                store.save(server, Map.of("K", SECRET));
                return server;
            });
            saves.add(save);
            new Thread(save, "save-" + i).start();
        }

        // When
        start.countDown();

        // Then: nobody's tokens were written with a key that was replaced.
        for (int i = 0; i < processes; i++) {
            // The cause is reported in full: the message of the storage failure alone does not name the file operation.
            assertThat(saved(saves.get(i))).as("save-%d", i).isNull();
            assertThat(new McpCredentialStore(shared).load("server-" + i)).containsEntry("K", SECRET);
        }
    }

    /** Returns the failure of a save with its whole chain of causes, or {@code null} when it succeeded. */
    private static String saved(FutureTask<String> save) {
        try {
            save.get();
            return null;
        } catch (ExecutionException e) {
            StringBuilder chain = new StringBuilder();
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                chain.append(chain.length() == 0 ? "" : " <- ").append(cause);
            }
            return chain.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted: " + e;
        }
    }

    @Test
    void save_damagedKey_isRefusedAndTheKeyIsKept() throws IOException {
        McpCredentialStore store = new McpCredentialStore(directory);
        store.save("a", Map.of("K", SECRET));
        Path key = store.fileOf("a").resolveSibling("master.key");
        Files.write(key, new byte[] {1, 2, 3});

        assertThatThrownBy(() -> store.save("a", Map.of("K", "new"))).isInstanceOf(McpStorageException.class)
                .hasMessageContaining("master.key");

        assertThat(Files.readAllBytes(key)).containsExactly(1, 2, 3);
    }

    @Test
    void delete_server_removesOnlyItsFile() {
        McpCredentialStore store = new McpCredentialStore(directory);
        store.save("a", Map.of("K", SECRET));
        store.save("A", Map.of("K", "other"));

        store.delete("a");
        store.delete("a");

        assertThat(store.load("a")).isEmpty();
        assertThat(store.load("A")).containsEntry("K", "other");
    }

    @Test
    void save_directoryCannotBeCreated_failsWithoutSecret() throws IOException {
        Files.writeString(directory.resolve("credentials-java"), "a file in the way");
        McpCredentialStore store = new McpCredentialStore(directory);

        assertThatThrownBy(() -> store.save("a", Map.of("K", SECRET)))
                .isInstanceOf(McpStorageException.class)
                .hasMessageNotContaining(SECRET)
                .hasMessageNotContaining(directory.toString());
    }

    /**
     * Makes a directory reachable under a name of its own, so that a store behind it spells the directory
     * differently, as another process would. A process without the privilege to create symbolic links uses a
     * junction on Windows, and has nothing to test with elsewhere.
     *
     * @param link the name under which the directory is reached
     * @param target the directory that is reached
     * @return the link that was created
     * @throws IOException when the link cannot be created
     * @throws InterruptedException when the thread is interrupted while it waits for {@code mklink}
     */
    private static Path link(Path link, Path target) throws IOException, InterruptedException {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException noSymbolicLink) {
            if (!isWindows()) {
                assumeTrue(false, "symbolic links are not available: " + noSymbolicLink.getMessage());
                // Not reached: the assumption above ends the test.
                throw noSymbolicLink;
            }
            Process mklink = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).start();
            String output = new String(mklink.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = mklink.waitFor();
            assumeTrue(exit == 0 && Files.isDirectory(link), "mklink failed: " + output);
            return link;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().startsWith("windows");
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }
}
