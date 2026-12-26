/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Port of tests/unit_tests/manager/test_skill_upload_preview.py (pure {@code build_preview}/{@code read_file}
 * cases; the service cases live in {@link SkillUploadServiceTest}).
 *
 * @since 2026-12-18
 */
class PreviewTest {
    /** Python {@code _zip(files)}: {@code ZipFile.writestr} stores members uncompressed. */
    static byte[] zip(Map<String, byte[]> files) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream archive = new ZipOutputStream(buffer, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(file.getKey());
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(file.getValue().length);
                entry.setCompressedSize(file.getValue().length);
                CRC32 crc = new CRC32();
                crc.update(file.getValue());
                entry.setCrc(crc.getValue());
                archive.putNextEntry(entry);
                archive.write(file.getValue());
                archive.closeEntry();
            }
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
        return buffer.toByteArray();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** Python {@code _demo_package()}. */
    static byte[] demoPackage() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("demo/SKILL.md", bytes("# Demo Skill\n\nHello.\n"));
        files.put("demo/scripts/run.py", bytes("print('hi')\n"));
        files.put("demo/assets/logo.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
        files.put("demo/data.bin", new byte[] {0, 1, 2});
        files.put("README.md", bytes("outside skill root"));
        return zip(files);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> filesByPath(Map<String, Object> preview) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) preview.get("files")) {
            out.put((String) item.get("path"), item);
        }
        return out;
    }

    @Test
    void buildPreview_demoPackage_readsSkillMdAndRelativeFiles() {
        // Given / When
        Map<String, Object> preview = Preview.buildPreview(demoPackage());

        // Then
        assertThat((String) preview.get("skill_md")).startsWith("# Demo Skill");
        assertThat(preview.get("skill_md_truncated")).isEqualTo(false);
        Map<String, Map<String, Object>> files = filesByPath(preview);
        // Python sorted(relative.items()) order
        assertThat(files.keySet()).containsExactly("SKILL.md", "assets/logo.png", "data.bin", "scripts/run.py");
        assertThat(files.get("scripts/run.py").get("kind")).isEqualTo("text");
        assertThat(files.get("assets/logo.png").get("kind")).isEqualTo("image");
        assertThat(files.get("data.bin").get("kind")).isEqualTo("binary");
        assertThat(files.get("data.bin").get("size")).isEqualTo(3L);
    }

    @Test
    void buildPreview_zipSlip_throwsPackageInvalid() {
        // Given
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("../evil.txt", bytes("x"));
        files.put("SKILL.md", bytes("# demo"));

        // When / Then
        assertThatThrownBy(() -> Preview.buildPreview(zip(files)))
                .isInstanceOf(SkillUploadPackageInvalidError.class)
                .hasMessage("package contains an invalid path");
    }

    @Test
    void buildPreview_missingSkillMd_throwsPackageInvalid() {
        // Given / When / Then
        assertThatThrownBy(() -> Preview.buildPreview(zip(Map.of("README.md", bytes("# no skill")))))
                .isInstanceOf(SkillUploadPackageInvalidError.class)
                .hasMessageContaining("SKILL.md");
    }

    @Test
    void buildPreview_invalidArchive_throwsPackageInvalid() {
        // Given / When / Then
        assertThatThrownBy(() -> Preview.buildPreview(bytes("not-a-zip")))
                .isInstanceOf(SkillUploadPackageInvalidError.class)
                .hasMessage("package is not a valid zip archive");
    }

    @Test
    void buildPreview_duplicatePathsAfterNormalisation_throwsPackageInvalid() {
        // Given
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("SKILL.md", bytes("# a"));
        files.put("./SKILL.md", bytes("# b"));

        // When / Then
        assertThatThrownBy(() -> Preview.buildPreview(zip(files)))
                .isInstanceOf(SkillUploadPackageInvalidError.class)
                .hasMessage("package contains duplicate paths");
    }

    @Test
    void buildPreview_shallowestSkillMdWins_andBomIsStripped() {
        // Given
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("a/b/SKILL.md", bytes("deep"));
        files.put("z/skill.md", new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'o', 'k'});
        files.put("z/x.txt", bytes("x"));

        // When
        Map<String, Object> preview = Preview.buildPreview(zip(files));

        // Then
        assertThat(preview.get("skill_md")).isEqualTo("ok");
        assertThat(filesByPath(preview).keySet()).containsExactly("skill.md", "x.txt");
    }

    @Test
    void buildPreview_utf8NameWithoutUtf8Flag_decodesAsCp437LikePython() throws IOException {
        // Given: UTF-8 name bytes without general purpose bit 11; Python zipfile decodes them as cp437
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream archive = new ZipArchiveOutputStream(buffer)) {
            archive.setEncoding("UTF-8");
            archive.setUseLanguageEncodingFlag(false);
            archive.setCreateUnicodeExtraFields(ZipArchiveOutputStream.UnicodeExtraFieldPolicy.NEVER);
            for (String name : List.of("SKILL.md", "d\u00e9mo.txt")) {
                archive.putArchiveEntry(new ZipArchiveEntry(name));
                archive.write(bytes("x"));
                archive.closeArchiveEntry();
            }
        }

        // When
        Map<String, Object> preview = Preview.buildPreview(buffer.toByteArray());

        // Then
        assertThat(filesByPath(preview).keySet()).containsExactly("SKILL.md", "d\u251c\u2310mo.txt");
    }

    @Test
    void readFile_textAndImage_returnsMediaTypeAndContent() {
        // Given
        byte[] pkg = demoPackage();

        // When
        Preview.FileContent text = Preview.readFile(pkg, "scripts/run.py");
        Preview.FileContent image = Preview.readFile(pkg, "assets/logo.png");

        // Then
        assertThat(text.content()).isEqualTo(bytes("print('hi')\n"));
        assertThat(text.mediaType()).startsWith("text/");
        assertThat(text.truncated()).isFalse();
        assertThat(image.mediaType()).isEqualTo("image/png");
        assertThat(image.content()[0]).isEqualTo((byte) 0x89);
    }

    @Test
    void readFile_pathOutsideSkillRoot_rejected() {
        // Given
        byte[] pkg = demoPackage();

        // When / Then
        assertThatThrownBy(() -> Preview.readFile(pkg, "../README.md"))
                .isInstanceOf(SkillUploadPackageInvalidError.class);
        assertThatThrownBy(() -> Preview.readFile(pkg, "README.md"))
                .isInstanceOf(SkillUploadNotFoundError.class)
                .hasMessage("file not found in the package");
        assertThatThrownBy(() -> Preview.readFile(pkg, "./"))
                .isInstanceOf(SkillUploadNotFoundError.class);
    }

    @Test
    void readFile_largeTextFile_truncatedToOneMebibyte() {
        // Given
        byte[] big = new byte[Preview.MAX_TEXT_BYTES + 10];
        java.util.Arrays.fill(big, (byte) 'a');
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("SKILL.md", bytes("# s"));
        files.put("big.log", big);

        // When
        Preview.FileContent file = Preview.readFile(zip(files), "big.log");

        // Then
        assertThat(file.truncated()).isTrue();
        assertThat(file.content()).hasSize(Preview.MAX_TEXT_BYTES);
        assertThat(file.mediaType()).isEqualTo("application/octet-stream");
    }

    @Test
    void readFile_corruptedMember_throwsPackageInvalidLikePythonCrcCheck() {
        // Given: flip a content byte of a stored member so its CRC-32 no longer matches
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("SKILL.md", bytes("# s"));
        files.put("run.py", bytes("print('hi')\n"));
        byte[] pkg = zip(files);
        byte[] needle = bytes("print('hi')");
        int at = indexOf(pkg, needle);
        pkg[at] = 'P';

        // When / Then
        assertThatThrownBy(() -> Preview.readFile(pkg, "run.py"))
                .isInstanceOf(SkillUploadPackageInvalidError.class)
                .hasMessage("package content cannot be read");
    }

    @Test
    void mediaTypeAndKind_specialNamesAndExtensions_matchPython() {
        // Given / When / Then
        assertThat(Preview.kind("Dockerfile")).isEqualTo("text");
        assertThat(Preview.kind("a/.gitignore")).isEqualTo("text");
        assertThat(Preview.kind("x.SVG")).isEqualTo("image");
        assertThat(Preview.kind("noext")).isEqualTo("binary");
        assertThat(Preview.mediaType("a.md")).isEqualTo("text/markdown");
        assertThat(Preview.mediaType("a.py")).isEqualTo("text/x-python");
        assertThat(Preview.mediaType("a.json")).isEqualTo("application/json");
        assertThat(Preview.mediaType("a.unknownext")).isEqualTo("application/octet-stream");
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        throw new IllegalStateException("needle not found");
    }
}
