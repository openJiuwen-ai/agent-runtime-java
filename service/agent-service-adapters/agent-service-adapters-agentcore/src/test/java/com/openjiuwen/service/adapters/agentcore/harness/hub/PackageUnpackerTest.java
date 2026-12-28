/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Verifies that a connector package cannot write outside its directory or fill the disk. */
class PackageUnpackerTest {
    @TempDir
    Path workspace;

    private Path target;

    @BeforeEach
    void createTarget() throws IOException {
        target = Files.createDirectory(workspace.resolve("target"));
    }

    @Test
    void filesAndDirectoriesAreUnpacked() throws IOException {
        ArtifactDownloads.unpack(archive(zip("demo/", "demo/manifest.json", "./demo\\docs\\readme.md")), target);

        assertThat(target.resolve("demo/manifest.json")).hasContent("demo/manifest.json");
        assertThat(target.resolve("demo/docs/readme.md")).exists();
    }

    @Test
    void aNameThatIsNotUtf8IsKeptGarbled() throws IOException {
        ArtifactDownloads.unpack(archive(zip(Charset.forName("GB18030"), "manifest.json", "说明.md")), target);

        assertThat(target).isDirectoryContaining("glob:**manifest.json");
        assertThat(target.toFile().list()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../evil", "a/../../evil", "/evil", "\\evil", "C:\\evil", "a\\..\\..\\evil", "a/.. /evil",
        "a\0b"})
    void anUnsafePathWritesNothing(String name) throws IOException {
        assertThat(refusal(zip("good.txt", name)).code()).isEqualTo(HubFailure.MALFORMED);
        assertThat(target).isEmptyDirectory();
        assertThat(workspace.resolve("evil")).doesNotExist();
    }

    @Test
    void aLinkIsRefused() throws IOException {
        byte[] zip = zip("good.txt", "link");
        ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int second = lastIndexOf(zip, 0x02014b50);
        buffer.putInt(second + 38, 0120777 << 16);

        assertThat(refusal(zip)).hasMessage("ZIP 包含链接文件");
        assertThat(target).isEmptyDirectory();
    }

    @Test
    void namesThatMeetInOneFileAreRefused() throws IOException {
        assertThat(refusal(zip("a/readme.md", "A/README.md"))).hasMessage("ZIP 包含重复路径");
        assertThat(refusal(zip("a/b", "a/./b"))).hasMessage("ZIP 包含重复路径");
        assertThat(target).isEmptyDirectory();
    }

    @Test
    void tooManyEntriesAndTooDeepPathsAreRefused() throws IOException {
        String[] many = IntStream.rangeClosed(0, 10_000).mapToObj(index -> "f" + index).toArray(String[]::new);

        assertThat(refusal(zip(many))).hasMessage("ZIP 文件数量超过限制");
        assertThat(refusal(zip("d/".repeat(32) + "file")).code()).isEqualTo(HubFailure.MALFORMED);
        assertThat(target).isEmptyDirectory();
    }

    @Test
    void anEntryThatInflatesBeyondTheLimitIsRefusedAlsoWhenItDeclaresLess() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("bomb"));
            byte[] block = new byte[1024 * 1024];
            for (int index = 0; index < 65; index++) {
                zip.write(block);
            }
        }
        byte[] zip = bytes.toByteArray();
        assertThat(refusal(zip).code()).isEqualTo(HubFailure.TOO_LARGE);
        assertThat(target).isEmptyDirectory();

        ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN).putInt(lastIndexOf(zip, 0x02014b50) + 24, 10);
        assertThat(refusal(zip)).isNotNull();
        assertThat(target.resolve("bomb")).satisfiesAnyOf(file -> assertThat(file).doesNotExist(),
                file -> assertThat(Files.size(file)).isLessThanOrEqualTo(64L * 1024 * 1024));
    }

    @Test
    void aDamagedOrForeignFileIsMalformed() throws IOException {
        byte[] damaged = zip(StandardCharsets.UTF_8, "stored.txt");
        int crc = lastIndexOf(damaged, 0x02014b50) + 16;
        damaged[crc] ^= 1;

        for (byte[] content : List.of(damaged, new byte[0], "<html>".getBytes(StandardCharsets.UTF_8))) {
            assertThat(refusal(content).code()).isEqualTo(HubFailure.MALFORMED);
        }
    }

    private HubFailure refusal(byte[] zip) throws IOException {
        Path archive = archive(zip);
        return catchThrowableOfType(HubFailure.class, () -> ArtifactDownloads.unpack(archive, target));
    }

    private Path archive(byte[] zip) throws IOException {
        return Files.write(workspace.resolve("package.zip"), zip);
    }

    private static byte[] zip(String... names) throws IOException {
        return zip(StandardCharsets.UTF_8, names);
    }

    private static byte[] zip(Charset charset, String... names) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, charset)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    zip.write(name.getBytes(StandardCharsets.UTF_8));
                }
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static int lastIndexOf(byte[] zip, int signature) {
        ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int offset = zip.length - 4;
        while (buffer.getInt(offset) != signature) {
            offset--;
        }
        return offset;
    }
}
