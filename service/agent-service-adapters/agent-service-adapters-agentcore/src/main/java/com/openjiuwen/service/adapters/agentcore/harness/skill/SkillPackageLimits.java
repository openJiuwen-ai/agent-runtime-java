/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.util.Locale;
import java.util.Map;

/**
 * Counts the content of one package against the limits of the product.
 *
 * <p>The sizes are counted twice with two instances: once as declared, before anything is written, and once as
 * really inflated, because a crafted header may declare less than the data holds.
 *
 * @since 2026-12-23
 */
final class SkillPackageLimits {
    /** Largest package file. */
    static final long MAX_PACKED_BYTES = 50L * 1024 * 1024;

    /** Largest content after inflating. */
    static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;

    /** Largest single file after inflating. */
    static final long MAX_FILE_BYTES = 32L * 1024 * 1024;

    /** Most files, and most directory entries. */
    static final int MAX_FILES = 5000;

    /** Most entries of any kind; macOS adds one entry of its own for each file and directory. */
    static final int MAX_ENTRIES = 4 * MAX_FILES;

    /** Most path segments of one entry, the file name included. */
    static final int MAX_DEPTH = 20;

    private int files;
    private int directories;
    private long totalBytes;

    static void checkPackedSize(long size) {
        if (size > MAX_PACKED_BYTES) {
            throw SkillPackageErrors.tooLarge("The skill package is " + megabytes(size) + " MB; the limit is "
                            + megabytes(MAX_PACKED_BYTES) + " MB.", "skillPackageTooLarge",
                    Map.of("sizeMB", megabytes(size), "limitMB", megabytes(MAX_PACKED_BYTES)));
        }
    }

    /**
     * Checks the number of all entries, before a list of them fills the memory.
     *
     * @param entries the number of entries the package holds
     */
    static void checkEntries(int entries) {
        if (entries > MAX_ENTRIES) {
            checkCount(entries);
        }
    }

    static void checkDepth(int segments) {
        if (segments > MAX_DEPTH) {
            throw SkillPackageErrors.tooLarge("The skill package is nested deeper than " + MAX_DEPTH + " levels.",
                    "uploadZipDepthExceeded", Map.of("limit", MAX_DEPTH));
        }
    }

    /**
     * Counts one directory entry. Python has no limit here; without one the entry table could fill the memory.
     */
    void addDirectory() {
        directories++;
        checkCount(directories);
    }

    /**
     * Counts one file with its declared size.
     *
     * @param name the name of the file that is counted
     * @param declaredSize the size the entry declares for the file
     */
    void addFile(String name, long declaredSize) {
        files++;
        checkCount(files);
        if (declaredSize > MAX_FILE_BYTES) {
            throw SkillPackageErrors.tooLarge("The file " + SkillPackageErrors.shown(name) + " has "
                            + megabytes(declaredSize) + " MB; the limit per file is " + megabytes(MAX_FILE_BYTES)
                            + " MB.", "skillPackageSingleFileTooLarge",
                    Map.of("fileName", SkillPackageErrors.shown(name), "sizeMB", megabytes(declaredSize),
                            "limitMB", megabytes(MAX_FILE_BYTES)));
        }
        addBytes(Math.max(declaredSize, 0));
    }

    /**
     * Counts bytes that were really read for one file.
     *
     * @param name the name of the file that is counted
     * @param fileBytesSoFar the number of bytes read for the file so far
     * @param count the number of bytes that are added
     */
    void addInflated(String name, long fileBytesSoFar, int count) {
        if (fileBytesSoFar > MAX_FILE_BYTES) {
            throw SkillPackageErrors.tooLarge("The file " + SkillPackageErrors.shown(name)
                            + " exceeds the limit per file of " + megabytes(MAX_FILE_BYTES) + " MB.",
                    "skillPackageSingleFileTooLargeStreaming",
                    Map.of("fileName", SkillPackageErrors.shown(name), "limitMB", megabytes(MAX_FILE_BYTES)));
        }
        addBytes(count);
    }

    /**
     * Megabytes with one decimal, the form the WebUI texts expect.
     *
     * @param bytes the number of bytes that is converted
     * @return the number of megabytes with one decimal, as text
     */
    static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024.0));
    }

    private void addBytes(long count) {
        totalBytes += count;
        if (totalBytes > MAX_TOTAL_BYTES) {
            throw SkillPackageErrors.tooLarge("The skill package exceeds " + megabytes(MAX_TOTAL_BYTES)
                            + " MB after unpacking.", "skillPackageUncompressedTooLarge",
                    Map.of("limitMB", megabytes(MAX_TOTAL_BYTES)));
        }
    }

    private static void checkCount(int count) {
        if (count > MAX_FILES) {
            throw SkillPackageErrors.tooLarge("The skill package has more than " + MAX_FILES + " files.",
                    "uploadZipFileCountExceeded", Map.of("limit", MAX_FILES));
        }
    }
}
