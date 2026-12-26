/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

/**
 * Covers the shared definition file: what survives a write, what is refused and which records count as custom.
 *
 * @since 2026-12-23
 */
class McpStateStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    private Path directory;

    @Test
    void update_unknownKeysAndPackagedRecords_arePreserved() throws IOException {
        // Given: a file of the Python kernel with a byte order mark, a packaged connector and keys unknown here.
        String packaged = "{\"transport\":\"stdio\",\"command\":\"x\",\"state\":\"connecting\",\"skills\":[\"a\"]}";
        write("\ufeff{\"version\":1,\"future\":{\"n\":1.10},\"mounts\":{\"m\":1},\"mcp\":{"
                + "\"pack\":" + packaged + ",\"mine\":{\"transport\":\"sse\",\"url\":\"u\",\"note\":[1,null]}}}");
        Files.createDirectories(directory.resolve("mcp_hub/pack"));
        McpStateStore store = new McpStateStore(directory);

        // When
        store.update(servers -> store.custom(servers, "mine").orElseThrow().put("state", "connected"));

        // Then
        JsonNode root = MAPPER.readTree(file().toFile());
        assertThat(root.at("/future/n").asText()).isEqualTo("1.1");
        assertThat(root.at("/mounts/m").asInt()).isEqualTo(1);
        assertThat(root.at("/mcp/pack")).isEqualTo(MAPPER.readTree(packaged));
        assertThat(root.at("/mcp/mine/note").toString()).isEqualTo("[1,null]");
        assertThat(root.at("/mcp/mine/state").asText()).isEqualTo("connected");
        assertThat(names(directory)).containsExactlyInAnyOrder("mcp_hub", "state.json");
    }

    @Test
    void customServers_packagedAndForeignRecords_areLeftOut() throws IOException {
        write("{\"mcp\":{\"pack\":{\"url\":\"u\"},\"tool\":{\"integration_type\":\"cli\",\"command\":\"c\"},"
                + "\"skill\":{\"server_id_scope\":\"mcp:skill\"},\"text\":\"x\",\"../up\":{\"url\":\"u\"},"
                + "\"mine\":{\"url\":\"u\"}}}");
        Files.createDirectories(directory.resolve("mcp_builtins/pack"));

        assertThat(new McpStateStore(directory).customServers()).containsOnlyKeys("mine");
    }

    @Test
    void update_unreadableFile_isRefusedAndUntouched() throws IOException {
        for (String content : List.of("", "{\"mcp\":{\"a\":{\"headers\":{\"K\":s3cret-value}}}}", "[]", "null",
                "{\"mcp\":[]}", "{} trailing")) {
            write(content);
            McpStateStore store = new McpStateStore(directory);

            assertThatThrownBy(() -> store.update(servers -> servers.put("a", Map.of("url", "u"))))
                    .as(content)
                    .isInstanceOf(McpStorageException.class)
                    .hasNoCause()
                    .hasMessageNotContaining("s3cret-value")
                    .hasMessageNotContaining(directory.toString());
            assertThat(Files.readString(file())).isEqualTo(content);
        }
    }

    @Test
    void update_nothingChanged_createsNoFile() {
        Path absent = directory.resolve("absent");

        new McpStateStore(absent).update(servers -> null);

        assertThat(absent).doesNotExist();
    }

    @Test
    void update_manyWriters_loseNoRecord() throws InterruptedException {
        // Given: every writer opens the state itself, as every request does.
        int writers = 16;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            String name = "server-" + i;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                new McpStateStore(directory).update(
                        servers -> servers.put(name, new LinkedHashMap<>(Map.of("url", "u"))));
            }, "writer-" + i);
            thread.start();
            threads.add(thread);
        }

        // When
        start.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        // Then
        assertThat(new McpStateStore(directory).customServers()).hasSize(writers);
    }

    private void write(String content) throws IOException {
        Files.writeString(file(), content);
    }

    private Path file() {
        return directory.resolve("state.json");
    }

    private static List<String> names(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString()).toList();
        }
    }
}
