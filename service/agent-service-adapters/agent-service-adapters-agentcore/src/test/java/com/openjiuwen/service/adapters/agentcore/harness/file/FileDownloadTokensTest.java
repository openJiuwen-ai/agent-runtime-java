/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Tests the download tokens. The golden tokens were produced by the Python product's
 * {@code jiuwenswarm/common/file_download_token.py} with the test secret below.
 */
class FileDownloadTokensTest {

    private static final String SECRET = "test-secret-not-for-production-0123456789";

    private static final String SESSION = "session-1";

    private static final String GOLDEN_DIGEST = "9827822f1d9a2ff99685e9f93882e992ed4c6717c31f107bd8d172251c1ad6e1";

    private static final String GOLDEN_PLAIN =
            "eyJwYXRoIjoiL3cvb3V0L3JlcG9ydC5wZGYiLCJzaWQiOiJzZXNzaW9uLTEiLCJkaWdlc3QiOiI5ODI3ODIyZjFkOWEyZmY5OTY4NWU5"
            + "ZjkzODgyZTk5MmVkNGM2NzE3YzMxZjEwN2JkOGQxNzIyNTFjMWFkNmUxIn0="
            + ".26572de2432ba0a87cfa1c6989d7db99978f62d9d2dfe6daddc5c1ef1dc37359";

    private static final String GOLDEN_ESCAPES =
            "eyJwYXRoIjoiL3cv5oqA6IO9IPCfmIAvYVwiYlxcY1xuXHRcdTAwMDFcdTAwMWZ_4oCoLnNraWxsIiwic2lkIjoi5Lya6K-dLTEiLCJk"
            + "aWdlc3QiOiI5ODI3ODIyZjFkOWEyZmY5OTY4NWU5ZjkzODgyZTk5MmVkNGM2NzE3YzMxZjEwN2JkOGQxNzIyNTFjMWFkNmUxIn0="
            + ".1847d6259fea1aa43e2dc69d0bca867b0d4d48b5a9d4ec75c0704292da79cc66";

    private static final String GOLDEN_HTTP_BASE =
            "eyJwYXRoIjoiL3cvb3V0L3JlcG9ydC5wZGYiLCJzaWQiOiJzZXNzaW9uLTEiLCJkaWdlc3QiOiI5ODI3ODIyZjFkOWEyZmY5OTY4NWU5"
            + "ZjkzODgyZTk5MmVkNGM2NzE3YzMxZjEwN2JkOGQxNzIyNTFjMWFkNmUxIiwiZG93bmxvYWRfaHR0cF9iYXNlIjoiaHR0cDovL2JyaWRn"
            + "ZToxODA5MiJ9.d3701d27119f1e1ca53a2919a2bc445fb003fb8e0633bf06d2853dadbf962a90";

    /** The path and the session of {@link #GOLDEN_ESCAPES}: CJK, an emoji, a quote, control and line characters. */
    private static final String ESCAPED_PATH =
            "/w/\u6280\u80fd \ud83d\ude00/a\"b\\c\n\t\u0001\u001f\u007f\u2028.skill";

    private static final String CJK_SESSION = "\u4f1a\u8bdd-1";

    @TempDir
    Path directory;

    private final Map<String, String> environment = new HashMap<>();

    private Path file;

    private FileDownloadTokens tokens;

    @BeforeEach
    void setUp() throws IOException {
        environment.put("JIUWENSWARM_FILE_DOWNLOAD_SECRET", SECRET);
        // On macOS the temporary directory is reached through a link, and a token names a real path.
        file = Files.writeString(directory.toRealPath().resolve("report.pdf"), "golden content\n");
        tokens = new FileDownloadTokens(directory.resolve("config"), environment::get);
    }

    @Test
    void encode_payloadsOfThePythonProduct_sameBytes() {
        assertThat(FileDownloadTokens.encode(payload("/w/out/report.pdf", SESSION), SECRET)).isEqualTo(GOLDEN_PLAIN);
        assertThat(FileDownloadTokens.encode(payload(ESCAPED_PATH, CJK_SESSION), SECRET)).isEqualTo(GOLDEN_ESCAPES);
        Map<String, String> routed = payload("/w/out/report.pdf", SESSION);
        routed.put("download_http_base", "http://bridge:18092");
        assertThat(FileDownloadTokens.encode(routed, SECRET)).isEqualTo(GOLDEN_HTTP_BASE);
    }

    @Test
    void verifiedPayload_tokenOfThePythonProduct_fieldsAreRead() {
        JsonNode payload = FileDownloadTokens.verifiedPayload(GOLDEN_ESCAPES, SECRET).orElseThrow();

        assertThat(payload.get("path").asText()).isEqualTo(ESCAPED_PATH);
        assertThat(payload.get("sid").asText()).isEqualTo(CJK_SESSION);
        assertThat(payload.get("digest").asText()).isEqualTo(GOLDEN_DIGEST);
    }

    @Test
    void issue_file_tokenNamesPathSessionAndDigest() {
        String token = tokens.issue(file, SESSION).orElseThrow();

        assertThat(token).isEqualTo(FileDownloadTokens.encode(payload(file.toString(), SESSION), SECRET));
        assertThat(tokens.resolve(token, SESSION)).contains(file);
        assertThat(tokens.resolve(token, " session-1 ")).contains(file);
    }

    @Test
    void issue_httpBaseConfigured_addressIsAddedWithoutTrailingSlashes() {
        environment.put("JIUWENSWARM_AGENT_HTTP_BASE", " http://bridge:18092// ");
        Map<String, String> routed = payload(file.toString(), SESSION);
        routed.put("download_http_base", "http://bridge:18092");

        String token = tokens.issue(file, SESSION).orElseThrow();

        assertThat(token).isEqualTo(FileDownloadTokens.encode(routed, SECRET));
        assertThat(tokens.resolve(token, SESSION)).contains(file);
        environment.put("JIUWENSWARM_AGENT_DOWNLOAD_HTTP_BASE", "http://first:1");
        routed.put("download_http_base", "http://first:1");
        assertThat(tokens.issue(file, SESSION)).contains(FileDownloadTokens.encode(routed, SECRET));
    }

    @Test
    void issue_missingFileDirectoryOrSession_noToken() {
        assertThat(tokens.issue(directory.resolve("absent.pdf"), SESSION)).isEmpty();
        assertThat(tokens.issue(directory, SESSION)).isEmpty();
        assertThat(tokens.issue(file, " ")).isEmpty();
        assertThat(tokens.issue(file, null)).isEmpty();
    }

    @Test
    void resolve_otherSessionOrNoSession_refused() {
        String token = tokens.issue(file, SESSION).orElseThrow();

        assertThat(tokens.resolve(token, "session-2")).isEmpty();
        assertThat(tokens.resolve(token, "")).isEmpty();
        assertThat(tokens.resolve(token, null)).isEmpty();
    }

    @Test
    void resolve_changedOrMissingFile_refused() throws IOException {
        String token = tokens.issue(file, SESSION).orElseThrow();

        Files.writeString(file, "Golden content\n");
        assertThat(tokens.resolve(token, SESSION)).isEmpty();
        assertThat(tokens.issue(file, SESSION).orElseThrow()).isNotEqualTo(token);

        Files.delete(file);
        assertThat(tokens.resolve(token, SESSION)).isEmpty();
        Files.createDirectory(file);
        assertThat(tokens.resolve(token, SESSION)).isEmpty();
    }

    @Test
    void resolve_damagedToken_refused() {
        String token = tokens.issue(file, SESSION).orElseThrow();
        int separator = token.indexOf('.');
        String otherPayload = FileDownloadTokens.encode(payload("/etc/hosts", SESSION), SECRET);

        assertThat(tokens.resolve(null, SESSION)).isEmpty();
        assertThat(tokens.resolve("", SESSION)).isEmpty();
        assertThat(tokens.resolve(token.substring(0, separator), SESSION)).isEmpty();
        assertThat(tokens.resolve(token + ".x", SESSION)).isEmpty();
        assertThat(tokens.resolve(token.substring(0, token.length() - 1), SESSION)).isEmpty();
        assertThat(tokens.resolve(otherPayload.substring(0, otherPayload.indexOf('.'))
                + token.substring(separator), SESSION)).isEmpty();
        assertThat(tokens.resolve(signed("not json"), SESSION)).isEmpty();
        assertThat(tokens.resolve(signed("[1]"), SESSION)).isEmpty();
    }

    @Test
    void resolve_otherSecret_refused() {
        String token = tokens.issue(file, SESSION).orElseThrow();

        environment.put("JIUWENSWARM_FILE_DOWNLOAD_SECRET", SECRET + "x");

        assertThat(tokens.resolve(token, SESSION)).isEmpty();
    }

    @Test
    void resolve_expiry_onlyCurrentTokensAreAccepted() {
        assertThat(resolveWith("\"exp\":4102444800")).contains(file);
        assertThat(resolveWith("\"exp\":4102444800.5,\"purpose\":\"asset_export\"")).contains(file);
        assertThat(resolveWith("\"exp\":1000000000")).isEmpty();
        assertThat(resolveWith("\"exp\":null")).isEmpty();
        assertThat(resolveWith("\"exp\":\"4102444800\"")).isEmpty();
    }

    @Test
    void resolve_fieldsOfAnotherTokenKind_refused() {
        assertThat(resolveWith("\"purpose\":\"asset_export\"")).isEmpty();
        assertThat(resolveWith("\"exp\":4102444800,\"kind\":\"verified_asset_v1\"")).isEmpty();
        assertThat(tokens.resolve(signed("{\"path\":\"report.pdf\",\"sid\":\"session-1\"}"), SESSION)).isEmpty();
        assertThat(tokens.resolve(signed("{\"sid\":\"session-1\",\"exp\":4102444800}"), SESSION)).isEmpty();
    }

    @Test
    void resolve_pythonTokenWithoutDigest_accepted() {
        Map<String, String> payload = payload(file.toString(), SESSION);
        payload.remove("digest");

        assertThat(tokens.resolve(FileDownloadTokens.encode(payload, SECRET), SESSION)).contains(file);
    }

    @Test
    void issue_linkInsteadOfTheCheckedFile_noToken() throws IOException {
        Path outside = Files.createDirectory(file.resolveSibling("other-tenant"));
        Files.writeString(outside.resolve("report.pdf"), "secret");
        link(file.resolveSibling("linked.pdf"), outside.resolve("report.pdf"));
        link(file.resolveSibling("linked-directory"), outside);

        assertThat(tokens.issue(file.resolveSibling("linked.pdf"), SESSION)).isEmpty();
        assertThat(tokens.issue(file.resolveSibling("linked-directory").resolve("report.pdf"), SESSION)).isEmpty();
    }

    @Test
    void resolve_fileReplacedByALink_refusedEvenWithTheSameContent() throws IOException {
        String token = tokens.issue(file, SESSION).orElseThrow();
        Path moved = Files.move(file, file.resolveSibling("moved.pdf"));
        link(file, moved);

        assertThat(tokens.resolve(token, SESSION)).isEmpty();
    }

    @Test
    void resolve_directoryReachedThroughALink_onlyWithADigest() throws IOException {
        Path data = file.resolveSibling("data");
        link(data, file.getParent());
        Map<String, String> payload = payload(data.resolve("report.pdf").toString(), SESSION);

        // Python signs the path as the agent wrote it. The digest binds the content, wherever the path leads.
        assertThat(tokens.resolve(FileDownloadTokens.encode(payload, SECRET), SESSION))
                .contains(data.resolve("report.pdf"));
        payload.remove("digest");
        assertThat(tokens.resolve(FileDownloadTokens.encode(payload, SECRET), SESSION)).isEmpty();
    }

    private static void link(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }
    }

    private Optional<Path> resolveWith(String extraFields) {
        String base = new String(Base64.getUrlDecoder().decode(FileDownloadTokens.encode(
                payload(file.toString(), SESSION), SECRET).split("\\.")[0]), StandardCharsets.UTF_8);
        return tokens.resolve(signed(base.substring(0, base.length() - 1) + "," + extraFields + "}"), SESSION);
    }

    private static Map<String, String> payload(String path, String session) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("path", path);
        payload.put("sid", session);
        payload.put("digest", GOLDEN_DIGEST);
        return payload;
    }

    /** Signs any text independently of the code under test. */
    private static String signed(String text) {
        try {
            String encoded = Base64.getUrlEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return encoded + "." + HexFormat.of().formatHex(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException missing) {
            throw new AssertionError(missing);
        }
    }
}
