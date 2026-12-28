/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubPackageDownloader;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Unpacks a connector package from an untrusted source with the limits of {@link HubPackageDownloader}. All entries
 * are checked before the first file is written.
 *
 * @since 2026-12-28
 */
final class PackageUnpacker {
    private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*", Pattern.DOTALL);

    // Windows drops trailing dots and spaces, so ".. " could become "..".
    private static final Pattern DOTS_AND_SPACES = Pattern.compile("[. ]{2,}");
    private static final int END_HEADER = 0x06054b50;
    private static final int END_BYTES = 22;
    private static final int ENTRY_HEADER = 0x02014b50;
    private static final int ENTRY_BYTES = 46;
    private static final int MAX_COMMENT_BYTES = 0xFFFF;
    private static final int FILE_TYPE = 0170000;
    private static final int LINK = 0120000;
    private static final int BUFFER_BYTES = 64 * 1024;

    private PackageUnpacker() {
    }

    /**
     * Implements {@link ArtifactDownloads#unpack(Path, Path)}.
     *
     * @param archive the ZIP file of the package
     * @param directory an existing directory that receives the files
     */
    static void unpack(Path archive, Path directory) {
        try (ZipFile zip = open(archive)) {
            Map<ZipEntry, Path> targets = targets(zip, directory.toRealPath());
            refuseLinks(archive);
            long total = 0L;
            for (Map.Entry<ZipEntry, Path> target : targets.entrySet()) {
                if (target.getKey().isDirectory()) {
                    Files.createDirectories(target.getValue());
                } else {
                    Files.createDirectories(target.getValue().getParent());
                    total += copy(zip, target.getKey(), target.getValue(), total);
                }
            }
        } catch (ZipException | EOFException error) {
            throw new HubFailure(HubFailure.MALFORMED, "下载内容不是有效 ZIP 文件", 0, error);
        } catch (IOException error) {
            // Messages of the file system hold paths of the server.
            throw new HubFailure(HubFailure.MALFORMED,
                    "ZIP 解包失败（" + error.getClass().getSimpleName() + "）", 0, error);
        }
    }

    /**
     * Opens the archive, also when its names are not UTF-8; ISO 8859-1 accepts them garbled, as Python does.
     *
     * @param archive the ZIP file of the package
     * @return the opened archive, which the caller closes
     * @throws IOException when the file cannot be read or is no ZIP file
     */
    private static ZipFile open(Path archive) throws IOException {
        try {
            return new ZipFile(archive.toFile(), StandardCharsets.UTF_8);
        } catch (ZipException error) {
            return new ZipFile(archive.toFile(), StandardCharsets.ISO_8859_1);
        }
    }

    private static Map<ZipEntry, Path> targets(ZipFile zip, Path root) {
        if (zip.size() > HubPackageDownloader.MAX_FILE_COUNT) {
            throw refused("ZIP 文件数量超过限制");
        }
        Map<ZipEntry, Path> targets = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        long total = 0L;
        for (ZipEntry entry : Collections.list(zip.entries())) {
            List<String> segments = segments(entry.getName().replace('\\', '/'));
            if (segments.isEmpty()) {
                continue;
            }
            String name = String.join("/", segments);
            // macOS and Windows ignore case, macOS also the composition of characters.
            if (!names.add(Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT))) {
                throw refused("ZIP 包含重复路径");
            }
            total += Math.max(entry.getSize(), 0);
            checkSizes(entry.getSize(), total);
            targets.put(entry, target(root, name));
        }
        return targets;
    }

    private static List<String> segments(String name) {
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\0') >= 0 || DRIVE.matcher(name).matches()) {
            throw refused("ZIP 包含非法路径");
        }
        List<String> segments = new ArrayList<>();
        for (String segment : name.split("/")) {
            if (DOTS_AND_SPACES.matcher(segment).matches()) {
                throw refused("ZIP 包含非法路径");
            }
            if (!segment.isEmpty() && !".".equals(segment)) {
                segments.add(segment);
            }
        }
        if (segments.size() > HubPackageDownloader.MAX_PATH_DEPTH) {
            throw refused("ZIP 包含非法路径");
        }
        return segments;
    }

    private static Path target(Path root, String name) {
        Path target;
        try {
            target = root.resolve(name).normalize();
        } catch (InvalidPathException error) {
            throw new HubFailure(HubFailure.MALFORMED, "ZIP 包含非法路径", 0, error);
        }
        if (!target.startsWith(root) || target.equals(root)) {
            throw refused("ZIP 包含非法路径");
        }
        return target;
    }

    /**
     * Refuses links. {@link ZipFile} does not tell the file type, so the table of contents is read here. An archive
     * crafted to show another table here gains nothing: only plain files and directories are ever written.
     *
     * @param archive the ZIP file of the package
     * @throws IOException when the file cannot be read or its table of contents is damaged
     */
    private static void refuseLinks(Path archive) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(archive)) {
            long tailStart = Math.max(0, channel.size() - END_BYTES - MAX_COMMENT_BYTES);
            ByteBuffer tail = read(channel, tailStart, channel.size() - tailStart);
            int end = tail.limit() - END_BYTES;
            while (end >= 0 && tail.getInt(end) != END_HEADER) {
                end--;
            }
            if (end < 0) {
                throw new ZipException("no table of contents");
            }
            long size = Integer.toUnsignedLong(tail.getInt(end + 12));
            long start = tailStart + end - size;
            if (start < 0 || size > Integer.MAX_VALUE) {
                throw new ZipException("the table of contents is damaged");
            }
            ByteBuffer table = read(channel, start, size);
            int offset = 0;
            while (offset + ENTRY_BYTES <= table.limit() && table.getInt(offset) == ENTRY_HEADER) {
                if ((table.getInt(offset + 38) >>> 16 & FILE_TYPE) == LINK) {
                    throw refused("ZIP 包含链接文件");
                }
                offset += ENTRY_BYTES + Short.toUnsignedInt(table.getShort(offset + 28))
                        + Short.toUnsignedInt(table.getShort(offset + 30))
                        + Short.toUnsignedInt(table.getShort(offset + 32));
            }
        }
    }

    private static ByteBuffer read(SeekableByteChannel channel, long start, long size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate((int) size).order(ByteOrder.LITTLE_ENDIAN);
        channel.position(start);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) {
                throw new EOFException();
            }
        }
        return buffer.flip();
    }

    private static long copy(ZipFile zip, ZipEntry entry, Path target, long totalBefore) throws IOException {
        CRC32 checksum = new CRC32();
        long size = 0L;
        try (InputStream source = zip.getInputStream(entry);
                OutputStream sink = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[BUFFER_BYTES];
            for (int count = source.read(buffer); count >= 0; count = source.read(buffer)) {
                size += count;
                // Counted again, because a crafted header may declare less than the data holds.
                checkSizes(size, totalBefore + size);
                checksum.update(buffer, 0, count);
                sink.write(buffer, 0, count);
            }
        }
        if (checksum.getValue() != entry.getCrc()) {
            throw refused("下载 ZIP 文件已损坏");
        }
        return size;
    }

    private static void checkSizes(long fileBytes, long totalBytes) {
        if (fileBytes > HubPackageDownloader.MAX_SINGLE_FILE_BYTES) {
            throw new HubFailure(HubFailure.TOO_LARGE, "ZIP 单文件大小超过限制", 0, null);
        }
        if (totalBytes > HubPackageDownloader.MAX_TOTAL_UNCOMPRESSED_BYTES) {
            throw new HubFailure(HubFailure.TOO_LARGE, "ZIP 解包总大小超过限制", 0, null);
        }
    }

    private static HubFailure refused(String message) {
        return new HubFailure(HubFailure.MALFORMED, message, 0, null);
    }
}
