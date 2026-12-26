/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * File operations of the skill store.
 *
 * @since 2026-12-23
 */
final class FileTrees {

    private FileTrees() {
    }

    /**
     * Replaces a file so that a reader sees either the old or the new content.
     *
     * @param target the file
     * @param content its new content
     * @param temporaryDirectory directory on the same file system that receives the temporary file
     * @throws IOException when the file cannot be written; the old content is then still in place
     */
    static void replaceFile(Path target, byte[] content, Path temporaryDirectory) throws IOException {
        Path temporary = Files.createTempFile(temporaryDirectory, "." + target.getFileName() + ".", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | AccessDeniedException ignored) {
                // Windows refuses the atomic form while another process has the file open.
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Deletes a directory tree without following links out of it.
     *
     * @param root the tree, may be missing or itself a link
     * @throws IOException when an entry cannot be deleted
     */
    static void delete(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                if (isLink(attributes)) {
                    Files.delete(directory);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Tells whether an entry leads somewhere else.
     *
     * @param attributes attributes read without following links
     * @return true for a symbolic link and for a Windows directory junction, which Java reports as a directory that is
     *         also "other"
     */
    static boolean isLink(BasicFileAttributes attributes) {
        return attributes.isSymbolicLink() || attributes.isDirectory() && attributes.isOther();
    }
}
