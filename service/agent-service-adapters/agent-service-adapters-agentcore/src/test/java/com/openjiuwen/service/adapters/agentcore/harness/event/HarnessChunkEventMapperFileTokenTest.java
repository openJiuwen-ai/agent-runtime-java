/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.tools.SendFileToolkit;
import com.openjiuwen.service.spec.dto.QueryChunk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Tests the download token of the {@code chat.file} event. */
class HarnessChunkEventMapperFileTokenTest {

    private static final String SESSION = "session-1";

    @TempDir(factory = DirectoryWithoutDigits.class)
    Path directory;

    @Test
    void visibleEvents_withTokens_fileCarriesASignedAddress() throws IOException {
        FileDownloadTokens tokens = tokens("s".repeat(32));
        Path report = Files.writeString(directory.resolve("report.pdf"), "report");
        Path skill = Files.writeString(directory.resolve("demo.skill"), "package");
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper(0, "demo", SESSION, tokens);

        List<Map<String, Object>> files = deliver(mapper, report, skill);

        assertThat(files).hasSize(2);
        assertThat(files.get(0)).containsOnlyKeys("path", "name", "size", "mime_type", "download_url",
                "download_token", "is_skill_package").containsEntry("path", report.toString())
                .containsEntry("is_skill_package", false);
        assertThat(files.get(1)).containsEntry("is_skill_package", true);
        String token = (String) files.get(1).get("download_token");
        assertThat(tokens.resolve(token, SESSION)).contains(skill);
        String prefix = "/file-api/download?token=";
        String url = (String) files.get(1).get("download_url");
        assertThat(url).startsWith(prefix);
        String parameter = url.substring(prefix.length());
        assertThat(parameter).doesNotContain("=", "&", "/");
        assertThat(URLDecoder.decode(parameter, StandardCharsets.UTF_8)).isEqualTo(token);
        assertThat(mapper.toolEvents()).anyMatch(event -> files.equals(event.get("files")));
    }

    @Test
    void visibleEvents_noTokenPossible_eventIsUnchanged() throws IOException {
        Path report = Files.writeString(directory.resolve("report.pdf"), "report");
        Path home = Files.createDirectories(directory.resolve("home/.jiuwenswarm/config"));
        Files.writeString(home.resolve(".file_download_secret"), "sg://vault/reference");
        FileDownloadTokens unusable = tokens(null);

        List<Map<String, Object>> today = deliver(new HarnessChunkEventMapper(0, "demo", SESSION), report);

        assertThat(today.get(0)).containsOnlyKeys("path", "name", "size", "mime_type", "download_url")
                .containsEntry("download_url", "/file-api/download?session_id=session-1&path="
                        + URLEncoder.encode(report.toString(), StandardCharsets.UTF_8));
        assertThat(deliver(new HarnessChunkEventMapper(0, "demo", SESSION, null), report)).isEqualTo(today);
        assertThat(deliver(new HarnessChunkEventMapper(0, "demo", SESSION, unusable), report)).isEqualTo(today);
    }

    @Test
    void visibleEvents_fileGoneOrGrownSinceTheCheck_onlyThatFileHasNoToken() throws IOException {
        Path report = Files.writeString(directory.resolve("report.pdf"), "report");
        Path grown = directory.resolve("grown.bin");
        try (RandomAccessFile file = new RandomAccessFile(grown.toFile(), "rw")) {
            file.setLength(SendFileToolkit.MAX_FILE_BYTES + 1);
        }

        List<Map<String, Object>> files = deliver(
                new HarnessChunkEventMapper(0, "demo", SESSION, tokens("s".repeat(32))),
                directory.resolve("gone.pdf"), grown, report);

        assertThat(files.get(0)).doesNotContainKeys("download_token", "is_skill_package");
        assertThat(files.get(1)).doesNotContainKeys("download_token", "is_skill_package");
        assertThat(files.get(2)).containsKey("download_token");
    }

    @Test
    void visibleEvents_fileReplacedByALinkSinceTheCheck_hasNoToken() throws IOException {
        Path other = Files.writeString(directory.resolve("other.skill"), "of another tenant");
        Path delivered = directory.resolve("demo.skill");
        try {
            Files.createSymbolicLink(delivered, other);
        } catch (UnsupportedOperationException | IOException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }

        List<Map<String, Object>> files = deliver(
                new HarnessChunkEventMapper(0, "demo", SESSION, tokens("s".repeat(32))), delivered);

        assertThat(files.get(0)).doesNotContainKeys("download_token", "is_skill_package");
    }

    /**
     * The mapper masks tool results before it builds the file event, and the usual random directory name can look like
     * a telephone or identity number.
     */
    static final class DirectoryWithoutDigits implements TempDirFactory {

        @Override
        public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext context) throws IOException {
            String name = UUID.randomUUID().toString().chars()
                    .map(character -> Character.isDigit(character) ? character - '0' + 'g' : character)
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
            return Files.createDirectory(Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
                    .resolve("mapper-" + name));
        }
    }

    private FileDownloadTokens tokens(String secret) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("HOME", directory.resolve("home").toString());
        environment.put("USERPROFILE", directory.resolve("home").toString());
        environment.put("JIUWENSWARM_FILE_DOWNLOAD_SECRET", secret);
        return new FileDownloadTokens(directory.resolve("config"), environment::get);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> deliver(HarnessChunkEventMapper mapper, Path... paths) {
        List<Map<String, Object>> prepared = new ArrayList<>();
        for (Path path : paths) {
            prepared.add(Map.of("path", path.toString(), "name", path.getFileName().toString(), "size", 6,
                    "mime_type", "application/octet-stream"));
        }
        Map<String, Object> result = Map.of("type", "tool_output", "payload", Map.of("tool_call_id", "call-1",
                "tool_name", "send_file_to_user", "raw_output", Map.of("success", true, "files", prepared)));
        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", result));
        assertThat(events).hasSize(2);
        assertThat(events.get(1)).containsEntry("event_type", "chat.file");
        return (List<Map<String, Object>>) events.get(1).get("files");
    }
}
