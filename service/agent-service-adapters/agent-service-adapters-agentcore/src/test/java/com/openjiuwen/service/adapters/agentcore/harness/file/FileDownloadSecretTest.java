/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Tests where the shared secret is looked up and how a missing one is created. */
class FileDownloadSecretTest {

    private static final String FILE_NAME = ".file_download_secret";

    @TempDir
    Path root;

    private final Map<String, String> environment = new HashMap<>();

    private Path configDirectory;

    private Path homeConfig;

    private FileDownloadSecret secret;

    @BeforeEach
    void setUp() {
        environment.put("HOME", root.resolve("home").toString());
        environment.put("USERPROFILE", root.resolve("home").toString());
        homeConfig = root.resolve("home/.jiuwenswarm/config");
        configDirectory = root.resolve("java/config");
        secret = new FileDownloadSecret(configDirectory, environment::get);
    }

    @Test
    void find_severalSecrets_orderOfThePythonProduct() throws IOException {
        write(configDirectory, "c");
        assertThat(secret.find()).contains("c".repeat(32));
        write(homeConfig, "h");
        assertThat(secret.find()).contains("h".repeat(32));
        environment.put("JIUWENSWARM_DATA_DIR", root.resolve("data").toString());
        assertThat(secret.find()).contains("h".repeat(32));
        write(root.resolve("data/config"), "d");
        assertThat(secret.find()).contains("d".repeat(32));
        environment.put("JIUWENSWARM_WORKSPACE", root.resolve("workspace").toString());
        assertThat(secret.find()).isEmpty();
        write(root.resolve("workspace/config"), "w");
        assertThat(secret.find()).contains("w".repeat(32));
        environment.put("JIUWENSWARM_FILE_DOWNLOAD_SECRET", "e".repeat(31));
        assertThat(secret.find()).contains("w".repeat(32));
        environment.put("JIUWENSWARM_FILE_DOWNLOAD_SECRET", "e".repeat(32));
        assertThat(secret.find()).contains("e".repeat(32));
    }

    @Test
    void find_noSecret_nothingIsCreated() {
        assertThat(secret.find()).isEmpty();
        assertThat(root).isEmptyDirectory();
    }

    @Test
    void findOrCreate_noSecret_fileWithOwnerOnlyPermissions() throws IOException {
        String created = secret.findOrCreate().orElseThrow();

        Path file = configDirectory.resolve(FILE_NAME);
        assertThat(created).matches("[0-9a-f]{64}");
        assertThat(file).hasContent(created);
        assertThat(secret.findOrCreate()).contains(created);
        assertThat(secret.find()).contains(created);
        assertThat(homeConfig).doesNotExist();
        try (var files = Files.list(configDirectory)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .containsExactlyInAnyOrder(FILE_NAME, FILE_NAME + ".lock");
        }
        assumeTrue(Files.getFileStore(file).supportsFileAttributeView("posix"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
    }

    @Test
    void findOrCreate_environmentNamesADirectory_createdThere() {
        environment.put("JIUWENSWARM_DATA_DIR", root.resolve("data").toString());
        String inData = secret.findOrCreate().orElseThrow();
        assertThat(root.resolve("data/config").resolve(FILE_NAME)).hasContent(inData);

        environment.put("JIUWENSWARM_WORKSPACE", root.resolve("workspace").toString());
        String inWorkspace = secret.findOrCreate().orElseThrow();
        assertThat(root.resolve("workspace/config").resolve(FILE_NAME)).hasContent(inWorkspace);
        assertThat(configDirectory).doesNotExist();
    }

    @Test
    void findOrCreate_tooShortOrTooLongFile_replaced() throws IOException {
        Files.createDirectories(configDirectory);
        Path file = configDirectory.resolve(FILE_NAME);
        for (String unusable : List.of("", "x".repeat(31), " ".repeat(40), "x".repeat(4097))) {
            Files.writeString(file, unusable);
            assertThat(secret.find()).isEmpty();
            assertThat(secret.findOrCreate().orElseThrow()).matches("[0-9a-f]{64}");
            assertThat(file).hasContent(secret.find().orElseThrow());
        }
        Files.write(file, new byte[] {(byte) 0xff, (byte) 0xfe});
        assertThat(secret.findOrCreate().orElseThrow()).matches("[0-9a-f]{64}");
        Files.writeString(file, "\n" + "x".repeat(32) + " \r\n");
        assertThat(secret.findOrCreate()).contains("x".repeat(32));
    }

    @Test
    void findOrCreate_vaultReference_keptAndReportedOnceWithoutTheValue() throws IOException {
        String reference = "sg://jiuwenswarm/config/file_download_secret/of/the/vault";
        Files.createDirectories(homeConfig);
        Files.writeString(homeConfig.resolve(FILE_NAME), reference);
        Logger logger = (Logger) LoggerFactory.getLogger(FileDownloadSecret.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(secret.findOrCreate()).isEmpty();
            assertThat(secret.findOrCreate()).isEmpty();
            assertThat(secret.find()).isEmpty();
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(homeConfig.resolve(FILE_NAME)).hasContent(reference);
        assertThat(configDirectory).doesNotExist();
        assertThat(appender.list).filteredOn(event -> event.getLevel() == Level.WARN).hasSize(1);
        assertThat(appender.list).noneMatch(event -> event.getFormattedMessage().contains("sg://"));
    }

    @Test
    void findOrCreate_directoryCannotBeCreated_noSecret() throws IOException {
        Files.writeString(root.resolve("java"), "a file where a directory is needed");

        assertThat(secret.findOrCreate()).isEmpty();
    }

    @Test
    void findOrCreate_configDirectoryIsASymbolicLink_created() throws IOException {
        Path real = Files.createDirectories(root.resolve("real"));
        Files.createDirectories(configDirectory.getParent());
        try {
            Files.createSymbolicLink(configDirectory, real);
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }

        assertThat(real.resolve(FILE_NAME)).doesNotExist();
        assertThat(secret.findOrCreate()).isPresent();
        assertThat(real.resolve(FILE_NAME)).exists();
    }

    @Test
    void findOrCreate_concurrentInstances_oneSecret() throws Exception {
        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(threads));
        Set<Optional<String>> secrets = new HashSet<>();
        try {
            List<Future<Optional<String>>> results = new ArrayList<>();
            for (int index = 0; index < threads; index++) {
                FileDownloadSecret instance = new FileDownloadSecret(configDirectory, environment::get);
                results.add(pool.submit(() -> {
                    start.await();
                    return instance.findOrCreate();
                }));
            }
            start.countDown();
            for (Future<Optional<String>> result : results) {
                secrets.add(result.get());
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(secrets).hasSize(1).doesNotContain(Optional.empty());
    }

    private static void write(Path directory, String character) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(FILE_NAME), character.repeat(32) + "\n");
    }
}
