/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * File access shared by the MCP definitions and credentials: one lock per directory and atomic, owner-only writes.
 *
 * <p>The lock serialises the writers of this process only. The Python kernel takes no lock on these files either; the
 * two kernels are alternatives, not meant to run on one data directory at the same time.
 *
 * @since 2026-12-23
 */
final class McpFiles {
    private static final Logger log = LoggerFactory.getLogger(McpFiles.class);

    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final boolean IS_POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private McpFiles() {
    }

    /**
     * Returns the lock of an MCP directory.
     *
     * @param directory absolute, normalized directory
     * @return the lock, the same for every caller of this process
     */
    static ReentrantLock lockOf(Path directory) {
        return LOCKS.computeIfAbsent(directory, ignored -> new ReentrantLock());
    }

    /**
     * Replaces a file so that a reader sees either the old or the new content. Only the owner may read the new file:
     * both the definitions and the credentials can contain secrets. Where the file system has no POSIX permissions, the
     * file inherits the access rules of the data directory.
     *
     * @param target file to replace
     * @param content new content
     * @throws IOException when the file cannot be written; the old one is then unchanged
     */
    static void replace(Path target, byte[] content) throws IOException {
        write(target, content, temporary -> {
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | AccessDeniedException e) {
                // Windows refuses the atomic form while another process has the file open.
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        });
    }

    /**
     * Creates a file unless it exists. When several processes do this at once, one content wins and stays, and no
     * reader sees a part of it.
     *
     * @param target file to create
     * @param content its content
     * @throws IOException when the file cannot be written
     */
    static void createIfAbsent(Path target, byte[] content) throws IOException {
        try {
            write(target, content, temporary -> {
                try {
                    Files.createLink(target, temporary);
                } catch (FileAlreadyExistsException e) {
                    throw e;
                } catch (UnsupportedOperationException | FileSystemException e) {
                    // No hard links here. The check of this move is not atomic, but nothing better is left.
                    Files.move(temporary, target);
                }
            });
        } catch (FileAlreadyExistsException e) {
            log.debug("Another process created the file first, file={}", target.getFileName());
        }
    }

    /**
     * Creates a directory only the owner may enter.
     *
     * @param directory the directory; an existing one is left as it is
     * @throws IOException when it cannot be created
     */
    static void createPrivateDirectory(Path directory) throws IOException {
        Path parent = directory.getParent();
        if (Files.notExists(parent)) {
            // Only a missing parent is created here. An existing one may be a symbolic link to a directory that
            // other processes are changing at the same time; creating it as a directory then fails.
            Files.createDirectories(parent);
        }
        Files.createDirectories(directory, ownerOnly("rwx------"));
    }

    private static void write(Path target, byte[] content, Placement placement) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".mcp-", ".tmp", ownerOnly("rw-------"));
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            placement.place(temporary);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static FileAttribute<?>[] ownerOnly(String permissions) {
        return IS_POSIX ? new FileAttribute<?>[] {
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))
        } : new FileAttribute<?>[0];
    }

    /** Gives a complete temporary file its final name. */
    private interface Placement {
        /**
         * Moves the completed temporary file to the name it keeps.
         *
         * @param temporary the temporary file, complete and closed
         * @throws IOException when the file cannot be moved
         */
        void place(Path temporary) throws IOException;
    }
}
