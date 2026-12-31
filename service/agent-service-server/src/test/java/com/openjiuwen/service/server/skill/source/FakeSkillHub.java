/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A hub on the loopback interface with one skill in several versions, like the fixture server of the test cases.
 *
 * @since 2026-12-28
 */
final class FakeSkillHub implements AutoCloseable {
    static final String SKILL = "contract-skill";

    /** Requests as path and query, in the order they came. */
    final List<String> requests = new CopyOnWriteArrayList<>();

    /** Fields that replace or, with a null value, remove those of the catalogue entry. */
    final Map<String, Object> entry = new HashMap<>();

    /** Fields that replace or, with a null value, remove those of an artifact description, by version. */
    final Map<String, Map<String, Object>> artifacts = new HashMap<>();

    /** Packages that replace the regular one, by version. */
    final Map<String, byte[]> packages = new HashMap<>();

    /** Items of a search instead of the one skill. */
    List<Object> items;
    Object total = 1;
    int catalogueStatus = 200;
    boolean isTruncating;

    /** Runs before a package is sent. */
    Runnable beforePackage = () -> { };

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpServer server;

    FakeSkillHub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", this::answer);
        server.start();
    }

    String address() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hub";
    }

    static byte[] zip(String path, String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            ZipEntry entry = new ZipEntry(path);
            entry.setTime(0L);
            zip.putNextEntry(entry);
            zip.write(text.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return bytes.toByteArray();
    }

    static String body(String version) {
        return "Content of " + version;
    }

    byte[] packageOf(String version) {
        return packages.getOrDefault(version, zip(SKILL + "/SKILL.md",
                "---\nname: " + SKILL + "\ndescription: A skill\n---\n" + body(version) + "\n"));
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        requests.add(path + (query == null ? "" : "?" + query));
        if ("/hub/api/v1/plugins".equals(path)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("items", items != null ? items : List.of(catalogueEntry()));
            data.put("total", total);
            json(exchange, catalogueStatus, data);
        } else if (path.equals("/hub/api/v1/artifacts/" + SKILL)) {
            json(exchange, 200, artifact(query.substring("version=".length())));
        } else if (path.startsWith("/hub/packages/") && !path.endsWith("gone.zip")) {
            beforePackage.run();
            byte[] content = packageOf(path.substring("/hub/packages/".length(), path.length() - ".zip".length()));
            exchange.sendResponseHeaders(200, content.length + (isTruncating ? 64 : 0));
            exchange.getResponseBody().write(content);
            exchange.close();
        } else {
            json(exchange, 404, Map.of());
        }
    }

    private Map<String, Object> catalogueEntry() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("asset_id", SKILL);
        result.put("name", SKILL);
        result.put("latest_version_id", "v2");
        result.put("latest_version", "2.0.0");
        result.put("accessible", true);
        result.put("downloadable", true);
        return replaced(result, entry);
    }

    private Map<String, Object> artifact(String version) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("download_url", address() + "/packages/" + version + ".zip?signature=private");
        result.put("checksum_sha256", sha256(packageOf(version)));
        return replaced(result, artifacts.getOrDefault(version, Map.of()));
    }

    private static Map<String, Object> replaced(Map<String, Object> fields, Map<String, Object> changes) {
        fields.putAll(changes);
        fields.values().removeIf(java.util.Objects::isNull);
        return fields;
    }

    private void json(HttpExchange exchange, int status, Map<String, Object> data) throws IOException {
        byte[] content = mapper.writeValueAsBytes(Map.of("code", status, "message", "answer " + status, "data", data));
        exchange.sendResponseHeaders(status, content.length);
        exchange.getResponseBody().write(content);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
