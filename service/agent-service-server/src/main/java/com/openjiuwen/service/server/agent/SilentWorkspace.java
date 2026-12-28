/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.server.skill.FileTrees;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The workspace of a silent run: copies of the directories the task shares with the agent, and nothing else.
 *
 * <p>The file tools of the agent are confined to its workspace and refuse absolute paths. Copies give the agent exactly
 * the shared directories without weakening that rule, and a run that fails has not touched the originals.
 *
 * @since 2026-12-28
 */
final class SilentWorkspace {
    private final Path root;

    /** The copy of each shared directory. */
    private final Map<Path, Path> copies = new LinkedHashMap<>();

    private SilentWorkspace(Path root) {
        this.root = root;
    }

    /**
     * Creates the workspace.
     *
     * @param root directory of the workspace, created when missing
     * @param directories the shared directories, none inside another
     * @return the workspace
     * @throws IOException when a directory cannot be copied or holds a link
     */
    static SilentWorkspace create(Path root, List<Path> directories) throws IOException {
        SilentWorkspace workspace = new SilentWorkspace(root);
        Files.createDirectories(root);
        for (Path directory : directories) {
            Path original = directory.toAbsolutePath().normalize();
            // Numbered, because two directories may have the same name; the name itself can matter to the task.
            Path parent = Files.createDirectory(root.resolve(String.valueOf(workspace.copies.size() + 1)));
            Path copy = parent.resolve(original.getFileName());
            FileTrees.copy(original.toRealPath(), copy);
            workspace.copies.put(original, copy);
        }
        return workspace;
    }

    /**
     * Replaces the paths of the shared directories in a text by the paths the file tools of the agent accept.
     *
     * @param text a text with absolute paths
     * @return the text with paths relative to the workspace
     * @throws IOException when a shared directory is gone
     */
    String localize(String text) throws IOException {
        Map<String, String> paths = new LinkedHashMap<>();
        for (Map.Entry<Path, Path> entry : copies.entrySet()) {
            String local = root.relativize(entry.getValue()).toString().replace('\\', '/');
            paths.put(entry.getKey().toString(), local);
            paths.put(entry.getKey().toRealPath().toString(), local);
        }
        String result = text;
        // The longest first: a path can contain another one, as /private/var/x contains /var/x on macOS.
        for (String path : paths.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed())
                .toList()) {
            result = Pattern.compile(Pattern.quote(path) + "(?![\\p{L}\\p{N}_-])").matcher(result)
                    .replaceAll(Matcher.quoteReplacement(paths.get(path)));
        }
        return result;
    }

    /**
     * Makes the shared directories equal to their copies.
     *
     * @throws IOException when a copy holds a link, before anything is changed, or when a file cannot be written
     */
    void writeBack() throws IOException {
        for (Path copy : copies.values()) {
            requireNoLinks(copy);
        }
        for (Map.Entry<Path, Path> entry : copies.entrySet()) {
            mirror(entry.getValue(), entry.getKey().toRealPath());
        }
    }

    private static void requireNoLinks(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path child, BasicFileAttributes attributes) throws IOException {
                return check(child, attributes);
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                return check(file, attributes);
            }

            private FileVisitResult check(Path entry, BasicFileAttributes attributes) throws IOException {
                // Windows reports a directory junction as "other".
                if (attributes.isSymbolicLink() || attributes.isOther()) {
                    throw new IOException("The agent left a link: " + entry.getFileName());
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void mirror(Path source, Path target) throws IOException {
        for (Path old : entriesOf(target)) {
            Path counterpart = source.resolve(target.relativize(old).toString());
            boolean isKept = Files.exists(counterpart, LinkOption.NOFOLLOW_LINKS)
                    && Files.isDirectory(counterpart, LinkOption.NOFOLLOW_LINKS)
                    == Files.isDirectory(old, LinkOption.NOFOLLOW_LINKS);
            if (!isKept && Files.exists(old, LinkOption.NOFOLLOW_LINKS)) {
                FileTrees.delete(old);
            }
        }
        for (Path entry : entriesOf(source)) {
            Path counterpart = target.resolve(source.relativize(entry).toString());
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(counterpart);
                continue;
            }
            if (!Files.exists(counterpart) || Files.mismatch(entry, counterpart) != -1) {
                Files.copy(entry, counterpart, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /**
     * Lists the entries below a directory, every directory before its content.
     *
     * @param directory the directory that is walked
     * @return the paths of all files and directories below it, without the directory itself
     * @throws IOException when the directory cannot be read
     */
    private static List<Path> entriesOf(Path directory) throws IOException {
        try (Stream<Path> entries = Files.walk(directory)) {
            return entries.filter(entry -> !entry.equals(directory)).toList();
        }
    }
}
