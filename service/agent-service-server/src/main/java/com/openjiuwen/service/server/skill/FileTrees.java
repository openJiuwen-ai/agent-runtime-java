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
public final class FileTrees {
    private FileTrees() {
    }

    /**
     * Replaces a file so that a reader sees either the old or the new content.
     *
     * @param targetPath the file
     * @param content its new content
     * @param temporaryDirectoryPath directory on the same file system that receives the temporary file
     * @throws IOException when the file cannot be written; the old content is then still in place
     */
    static void replaceFile(Path targetPath, byte[] content, Path temporaryDirectoryPath) throws IOException {
        Path temporaryPath = Files.createTempFile(temporaryDirectoryPath, "." + targetPath.getFileName() + ".", ".tmp");
        try {
            try (FileChannel fileChannel = FileChannel.open(temporaryPath, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    fileChannel.write(buffer);
                }
                fileChannel.force(true);
            }
            try {
                Files.move(temporaryPath, targetPath, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | AccessDeniedException ignored) {
                Files.move(temporaryPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryPath);
        }
    }

    /**
     * Deletes a directory tree without following links out of it.
     *
     * @param rootPath the tree, may be missing or itself a link
     * @throws IOException when an entry cannot be deleted
     */
    public static void delete(Path rootPath) throws IOException {
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(rootPath, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directoryPath, BasicFileAttributes attributes)
                    throws IOException {
                if (isLink(attributes)) {
                    Files.delete(directoryPath);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path filePath, BasicFileAttributes attributes) throws IOException {
                Files.delete(filePath);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directoryPath, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.delete(directoryPath);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Copies a directory tree of regular files.
     *
     * @param source the tree
     * @param target directory that does not exist yet
     * @throws IOException when an entry cannot be copied or leads somewhere else
     */
    public static void copy(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                requireNoLink(directory, attributes);
                Files.createDirectory(target.resolve(source.relativize(directory).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                requireNoLink(file, attributes);
                Files.copy(file, target.resolve(source.relativize(file).toString()), LinkOption.NOFOLLOW_LINKS);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void requireNoLink(Path entry, BasicFileAttributes attributes) throws IOException {
        if (isLink(attributes)) {
            throw new IOException("A link cannot be copied: " + entry.getFileName());
        }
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
