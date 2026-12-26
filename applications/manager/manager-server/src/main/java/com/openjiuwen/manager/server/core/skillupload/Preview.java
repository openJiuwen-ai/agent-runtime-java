/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLConnection;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * Port of manager_server/core/skill_upload/preview.py.
 *
 * <p>Enterprise per-package skill upload approval: read-only preview for the management plane. The original ZIP is
 * only unpacked in memory and never written to disk; the browser only gets the file list and single file contents.
 * The safety limits match the upload / install side (file count, single file size, total unpacked size, directory
 * depth, Zip Slip and symbolic links).
 *
 * @since 2026-12-18
 */
public final class Preview {
    static final int MAX_FILES = 5000;
    static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;
    static final int MAX_DEPTH = 20;
    static final int MAX_TEXT_BYTES = 1024 * 1024;

    private static final String SKILL_MD = "skill.md";
    private static final int S_IFMT = 0170000;
    private static final int S_IFLNK = 0120000;
    private static final int UNIX_MODE_SHIFT = 16;
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private static final Map<String, String> IMAGE_MEDIA_TYPES = Map.ofEntries(
        Map.entry("png", "image/png"),
        Map.entry("jpg", "image/jpeg"),
        Map.entry("jpeg", "image/jpeg"),
        Map.entry("gif", "image/gif"),
        Map.entry("webp", "image/webp"),
        Map.entry("bmp", "image/bmp"),
        Map.entry("svg", "image/svg+xml"),
        Map.entry("ico", "image/x-icon"),
        Map.entry("avif", "image/avif"));

    private static final Map<String, String> TEXT_MEDIA_TYPES = Map.of(
        "md", "text/markdown",
        "markdown", "text/markdown",
        "mdx", "text/markdown",
        "json", "application/json",
        "yaml", "text/yaml",
        "yml", "text/yaml",
        "csv", "text/csv");

    private static final Set<String> TEXT_EXTENSIONS = buildTextExtensions();

    private static final Set<String> SPECIAL_TEXT_NAMES = Set.of(
        "dockerfile",
        "makefile",
        "cmakelists.txt",
        ".gitignore",
        ".gitattributes",
        ".dockerignore",
        ".editorconfig",
        ".npmrc",
        ".prettierrc",
        ".eslintrc",
        ".babelrc");

    /**
     * Python {@code mimetypes} default table entries for extensions the JDK file name map does not know or maps
     * differently; consulted before the JDK fallback to keep {@code mimetypes.guess_type} results.
     */
    private static final Map<String, String> PY_MIMETYPES = Map.ofEntries(
        Map.entry("py", "text/x-python"),
        Map.entry("js", "text/javascript"),
        Map.entry("mjs", "text/javascript"),
        Map.entry("html", "text/html"),
        Map.entry("htm", "text/html"),
        Map.entry("css", "text/css"),
        Map.entry("xml", "text/xml"),
        Map.entry("txt", "text/plain"),
        Map.entry("bat", "text/plain"),
        Map.entry("c", "text/plain"),
        Map.entry("h", "text/plain"),
        Map.entry("ksh", "text/plain"),
        Map.entry("pl", "text/plain"),
        Map.entry("sh", "application/x-sh"),
        Map.entry("csh", "application/x-csh"),
        Map.entry("tsv", "text/tab-separated-values"),
        Map.entry("pdf", "application/pdf"),
        Map.entry("zip", "application/zip"),
        Map.entry("tar", "application/x-tar"),
        Map.entry("wasm", "application/wasm"),
        Map.entry("mp3", "audio/mpeg"),
        Map.entry("wav", "audio/x-wav"),
        Map.entry("mp4", "video/mp4"),
        Map.entry("tif", "image/tiff"),
        Map.entry("tiff", "image/tiff"),
        Map.entry("doc", "application/msword"),
        Map.entry("xls", "application/vnd.ms-excel"),
        Map.entry("ppt", "application/vnd.ms-powerpoint"),
        Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
        Map.entry("bin", "application/octet-stream"),
        Map.entry("exe", "application/octet-stream"),
        Map.entry("so", "application/octet-stream"),
        Map.entry("a", "application/octet-stream"),
        Map.entry("o", "application/octet-stream"));

    /** Comparator matching Python {@code key=lambda path: (path.count("/"), path)}. */
    /**
     * Python {@code str} ordering: by Unicode code point (Java's natural order compares UTF-16 units, which differs
     * for characters outside the Basic Multilingual Plane).
     */
    static final Comparator<String> PY_STR_ORDER = Preview::comparePyStr;

    private static final Comparator<String> DEPTH_THEN_PATH =
        Comparator.comparingLong((String path) -> path.chars().filter(ch -> ch == '/').count())
            .thenComparing(PY_STR_ORDER);

    /**
     * Python {@code zipfile} decodes entry names without the UTF-8 flag (general purpose bit 11) as cp437 and
     * ignores the Info-ZIP Unicode path extra field.
     */
    private static final Charset ZIP_NAME_CHARSET = Charset.forName("IBM437");

    private Preview() {
    }

    /**
     * Content, media type and truncation flag of one package file (Python tuple {@code (bytes, str, bool)}).
     *
     * @param content file bytes (text files at most 1 MiB)
     * @param mediaType media type
     * @param truncated whether a text file was cut at 1 MiB
     */
    public record FileContent(byte[] content, String mediaType, boolean truncated) {
        /**
         * Defensive copy of the bytes.
         *
         * @return content bytes
         */
        @Override
        public byte[] content() {
            return content.clone();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof FileContent)) {
                return false;
            }
            FileContent that = (FileContent) other;
            return truncated == that.truncated && Arrays.equals(content, that.content)
                && mediaType.equals(that.mediaType);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * Arrays.hashCode(content) + mediaType.hashCode()) + Boolean.hashCode(truncated);
        }

        @Override
        public String toString() {
            return "FileContent[length=" + content.length + ", mediaType=" + mediaType + ", truncated=" + truncated
                + "]";
        }
    }

    /**
     * Parses the original package and returns the SKILL.md body and the file list relative to the skill root
     * (Python {@code build_preview}).
     *
     * @param packageBytes original ZIP
     * @return {@code skill_md}, {@code skill_md_truncated} and {@code files} ({@code path}/{@code size}/{@code kind})
     * @throws SkillUploadPackageInvalidError when the package cannot be unpacked safely
     */
    public static Map<String, Object> buildPreview(byte[] packageBytes) {
        try (ZipFile zf = openZip(packageBytes)) {
            Map<String, ZipArchiveEntry> files = indexFiles(zf);
            String root = skillRoot(files);
            Map<String, ZipArchiveEntry> relative = relativeFiles(files, root);
            String skillMdPath = relative.keySet().stream()
                .filter(path -> SKILL_MD.equals(baseName(path).toLowerCase(Locale.ROOT)))
                .min(DEPTH_THEN_PATH)
                .orElseThrow(() -> invalid("package does not contain SKILL.md"));
            byte[] raw = readMember(zf, relative.get(skillMdPath), MAX_TEXT_BYTES + 1L);
            boolean truncated = raw.length > MAX_TEXT_BYTES;

            List<Map<String, Object>> fileList = new ArrayList<>();
            for (Map.Entry<String, ZipArchiveEntry> entry : sortedByPath(relative).entrySet()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("path", entry.getKey());
                item.put("size", fileSize(entry.getValue()));
                item.put("kind", kind(entry.getKey()));
                fileList.add(item);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("skill_md", decodeUtf8Sig(Arrays.copyOf(raw, Math.min(raw.length, MAX_TEXT_BYTES))));
            out.put("skill_md_truncated", truncated);
            out.put("files", fileList);
            return out;
        } catch (IOException exc) {
            // Raised by ZipFile.close(); Python's context manager would surface it as an archive error too.
            throw new SkillUploadPackageInvalidError("package content cannot be read", exc);
        }
    }

    /**
     * Reads a single file under the skill root (Python {@code read_file}); text is returned up to 1 MiB.
     *
     * @param packageBytes original ZIP
     * @param path file path relative to the skill root
     * @return content, media type and truncation flag
     * @throws SkillUploadNotFoundError when the file is not in the package
     * @throws SkillUploadPackageInvalidError when the package cannot be unpacked safely
     */
    public static FileContent readFile(byte[] packageBytes, String path) {
        Optional<List<String>> parts = safeParts(path);
        if (parts.isEmpty()) {
            throw new SkillUploadNotFoundError("file not found in the package");
        }
        String requested = String.join("/", parts.get());

        try (ZipFile zf = openZip(packageBytes)) {
            Map<String, ZipArchiveEntry> files = indexFiles(zf);
            Map<String, ZipArchiveEntry> relative = relativeFiles(files, skillRoot(files));
            ZipArchiveEntry info = relative.get(requested);
            if (info == null) {
                throw new SkillUploadNotFoundError("file not found in the package");
            }
            boolean isText = "text".equals(kind(requested));
            byte[] raw = readMember(zf, info, isText ? MAX_TEXT_BYTES + 1L : MAX_FILE_BYTES);
            boolean truncated = isText && raw.length > MAX_TEXT_BYTES;
            return new FileContent(truncated ? Arrays.copyOf(raw, MAX_TEXT_BYTES) : raw, mediaType(requested),
                truncated);
        } catch (IOException exc) {
            // Raised by ZipFile.close(); mapped like the other archive errors.
            throw new SkillUploadPackageInvalidError("package content cannot be read", exc);
        }
    }

    private static SkillUploadPackageInvalidError invalid(String message) {
        return new SkillUploadPackageInvalidError(message);
    }

    /**
     * Normalises an in-archive path; illegal paths are rejected, empty paths give an empty result
     * (Python {@code _safe_parts}).
     */
    static Optional<List<String>> safeParts(String name) {
        String raw = (name == null ? "" : name).replace('\\', '/');
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        if (raw.indexOf('\0') >= 0 || raw.startsWith("/")) {
            throw invalid("package contains an invalid path");
        }
        List<String> parts = new ArrayList<>();
        for (String part : raw.split("/", -1)) {
            if (!part.isEmpty() && !".".equals(part)) {
                parts.add(part);
            }
        }
        if (parts.contains("..")) {
            throw invalid("package contains an invalid path");
        }
        if (parts.size() > MAX_DEPTH) {
            throw invalid("package directory depth exceeds the limit");
        }
        return parts.isEmpty() ? Optional.empty() : Optional.of(parts);
    }

    private static ZipFile openZip(byte[] packageBytes) {
        try {
            return ZipFile.builder()
                .setSeekableByteChannel(new SeekableInMemoryByteChannel(packageBytes))
                .setCharset(ZIP_NAME_CHARSET)
                .setUseUnicodeExtraFields(false)
                .get();
        } catch (IOException | IllegalArgumentException exc) {
            throw new SkillUploadPackageInvalidError("package is not a valid zip archive", exc);
        }
    }

    private static Map<String, ZipArchiveEntry> indexFiles(ZipFile zf) {
        Map<String, ZipArchiveEntry> files = new LinkedHashMap<>();
        long total = 0;
        Enumeration<ZipArchiveEntry> entries = zf.getEntries();
        for (ZipArchiveEntry info : Collections.list(entries)) {
            String name = pyZipName(info.getName());
            if (name.endsWith("/")) {
                continue;
            }
            Optional<List<String>> parts = safeParts(name);
            if (parts.isEmpty()) {
                continue;
            }
            int unixMode = (int) ((info.getExternalAttributes() & 0xFFFFFFFFL) >>> UNIX_MODE_SHIFT);
            if ((unixMode & S_IFMT) == S_IFLNK) {
                throw invalid("package contains a symbolic link");
            }
            if (info.getGeneralPurposeBit().usesEncryption()) {
                throw invalid("package contains an encrypted file");
            }
            long size = fileSize(info);
            if (size > MAX_FILE_BYTES) {
                throw invalid("package contains a file larger than the allowed limit");
            }
            total += size;
            if (total > MAX_TOTAL_BYTES) {
                throw invalid("package is larger than the allowed limit");
            }
            if (files.size() >= MAX_FILES) {
                throw invalid("package contains too many files");
            }
            String path = String.join("/", parts.get());
            if (files.containsKey(path)) {
                throw invalid("package contains duplicate paths");
            }
            files.put(path, info);
        }
        return files;
    }

    private static long fileSize(ZipArchiveEntry info) {
        return Math.max(0L, info.getSize());
    }

    private static String skillRoot(Map<String, ZipArchiveEntry> files) {
        String target = files.keySet().stream()
            .filter(path -> SKILL_MD.equals(baseName(path).toLowerCase(Locale.ROOT)))
            .min(DEPTH_THEN_PATH)
            .orElseThrow(() -> invalid("package does not contain SKILL.md"));
        int slash = target.lastIndexOf('/');
        return slash < 0 ? "" : target.substring(0, slash);
    }

    private static Map<String, ZipArchiveEntry> relativeFiles(Map<String, ZipArchiveEntry> files, String root) {
        String prefix = root.isEmpty() ? "" : root + "/";
        Map<String, ZipArchiveEntry> relative = new LinkedHashMap<>();
        for (Map.Entry<String, ZipArchiveEntry> entry : files.entrySet()) {
            String path = entry.getKey();
            if (!prefix.isEmpty() && !path.startsWith(prefix)) {
                continue;
            }
            relative.put(path.substring(prefix.length()), entry.getValue());
        }
        return relative;
    }

    private static String baseName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private static String extension(String path) {
        String name = baseName(path).toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }

    /**
     * File kind shown by the preview: {@code text}, {@code image} or {@code binary} (Python {@code _kind}).
     *
     * @param path relative path
     * @return kind
     */
    static String kind(String path) {
        String name = baseName(path).toLowerCase(Locale.ROOT);
        if (SPECIAL_TEXT_NAMES.contains(name)) {
            return "text";
        }
        String ext = extension(path);
        if (IMAGE_MEDIA_TYPES.containsKey(ext)) {
            return "image";
        }
        if (TEXT_EXTENSIONS.contains(ext)) {
            return "text";
        }
        return "binary";
    }

    /**
     * Media type of a file (Python {@code _media_type}): explicit tables first, then a {@code mimetypes} guess.
     *
     * @param path relative path
     * @return media type, {@code application/octet-stream} when unknown
     */
    static String mediaType(String path) {
        String ext = extension(path);
        String mediaType = IMAGE_MEDIA_TYPES.get(ext);
        if (mediaType == null) {
            mediaType = TEXT_MEDIA_TYPES.get(ext);
        }
        if (mediaType != null) {
            return mediaType;
        }
        String pyGuess = PY_MIMETYPES.get(ext);
        if (pyGuess != null) {
            return pyGuess;
        }
        String guessed = URLConnection.getFileNameMap().getContentTypeFor(baseName(path));
        return guessed != null ? guessed : "application/octet-stream";
    }

    /**
     * Python {@code ZipFile.open(info).read(limit)}: reads at most {@code limit} bytes and never more than the
     * declared size. Like Python's {@code ZipExtFile}, the CRC-32 is verified once the member has been read to its
     * end, so a corrupted member is reported as unreadable.
     */
    private static byte[] readMember(ZipFile zf, ZipArchiveEntry info, long limit) {
        try (InputStream handle = zf.getInputStream(info)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long declared = info.getSize();
            long remaining = declared >= 0 ? Math.min(limit, declared) : limit;
            boolean eof = false;
            while (remaining > 0) {
                int read = handle.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    eof = true;
                    break;
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
            byte[] data = out.toByteArray();
            boolean complete = eof || (declared >= 0 && data.length >= declared);
            if (complete && info.getCrc() >= 0) {
                CRC32 crc = new CRC32();
                crc.update(data);
                if (crc.getValue() != info.getCrc()) {
                    throw new IOException("Bad CRC-32 for file " + info.getName());
                }
            }
            return data;
        } catch (IOException | IllegalArgumentException | IllegalStateException exc) {
            // Python maps BadZipFile/OSError/RuntimeError/NotImplementedError/zlib.error the same way.
            throw new SkillUploadPackageInvalidError("package content cannot be read", exc);
        }
    }

    /** Python {@code ZipInfo.__init__}: an entry name is cut at its first NUL character. */
    private static String pyZipName(String name) {
        int nul = name.indexOf('\0');
        return nul < 0 ? name : name.substring(0, nul);
    }

    /** Python {@code sorted(dict.items())} on path keys: code-point order. */
    private static Map<String, ZipArchiveEntry> sortedByPath(Map<String, ZipArchiveEntry> files) {
        Map<String, ZipArchiveEntry> sorted = new TreeMap<>(PY_STR_ORDER);
        sorted.putAll(files);
        return sorted;
    }

    private static int comparePyStr(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    /** Python {@code bytes.decode("utf-8-sig", errors="replace")}. */
    private static String decodeUtf8Sig(byte[] raw) {
        int offset = 0;
        if (raw.length >= UTF8_BOM.length && raw[0] == UTF8_BOM[0] && raw[1] == UTF8_BOM[1]
            && raw[2] == UTF8_BOM[2]) {
            offset = UTF8_BOM.length;
        }
        return new String(raw, offset, raw.length - offset, StandardCharsets.UTF_8);
    }

    private static Set<String> buildTextExtensions() {
        List<String> exts = new ArrayList<>(TEXT_MEDIA_TYPES.keySet());
        exts.addAll(List.of(
            "txt", "log", "rst", "py", "pyw", "js", "jsx", "mjs", "cjs", "ts", "tsx", "vue", "toml", "ini", "cfg",
            "conf", "env", "sh", "bash", "zsh", "ps1", "bat", "cmd", "html", "htm", "css", "scss", "less", "xml",
            "tsv", "sql", "java", "c", "h", "cc", "cpp", "hpp", "cs", "go", "rs", "rb", "php", "swift", "kt",
            "gradle", "properties"));
        return Set.copyOf(exts);
    }
}
