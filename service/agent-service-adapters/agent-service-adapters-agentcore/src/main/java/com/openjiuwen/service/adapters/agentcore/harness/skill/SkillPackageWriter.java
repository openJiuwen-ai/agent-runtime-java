/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Validates a drafted skill and writes its package.
 *
 * @since 2026-12-23
 */
final class SkillPackageWriter {
    /** Largest package; {@code send_file_to_user} refuses a larger file, so nobody could save it. */
    static final long MAX_PACKAGE_BYTES = 4L * 1024 * 1024;

    private static final int MAX_AUTHORED_NAME = 64;
    private static final int MAX_AUTHORED_DESCRIPTION = 1024;
    private static final Pattern AUTHORED_NAME = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Set<String> SKIPPED_NAMES = Set.of("__pycache__", "node_modules", ".git", ".DS_Store");
    private static final int BUFFER_BYTES = 64 * 1024;

    private SkillPackageWriter() {
    }

    /**
     * Implements {@link SkillPackages#pack(Path, Path)}.
     *
     * @param skillDirectory the directory that holds the draft of the skill
     * @param targetDirectory the directory that receives the package
     * @return the path of the written package
     */
    static Path pack(Path skillDirectory, Path targetDirectory) {
        if (!Files.isRegularFile(skillDirectory.resolve(SkillPackages.SKILL_FILE), LinkOption.NOFOLLOW_LINKS)) {
            throw SkillPackageErrors.missingSkillMd();
        }
        SkillManifest manifest = SkillPackages.readManifest(skillDirectory);
        requireAuthoringRules(manifest);
        Path target = targetDirectory.resolve(manifest.name() + ".skill");
        try {
            write(compress(manifest.name(), collect(skillDirectory.toRealPath())), target);
        } catch (IOException error) {
            throw SkillPackageErrors.causedBy(SkillPackageErrors.unusablePackage("it cannot be written ("
                    + error.getClass().getSimpleName() + ")"), error);
        }
        return target;
    }

    private static void requireAuthoringRules(SkillManifest manifest) {
        if (manifest.name().length() > MAX_AUTHORED_NAME || !AUTHORED_NAME.matcher(manifest.name()).matches()) {
            throw SkillPackageErrors.invalidMetadata("the name must consist of lowercase letters, digits and single "
                    + "hyphens between them, at most " + MAX_AUTHORED_NAME + " characters");
        }
        String description = manifest.description();
        if (description.codePointCount(0, description.length()) > MAX_AUTHORED_DESCRIPTION) {
            throw SkillPackageErrors.invalidMetadata("the description is longer than " + MAX_AUTHORED_DESCRIPTION
                    + " characters");
        }
        if (description.contains("<") || description.contains(">")) {
            throw SkillPackageErrors.invalidMetadata("the description must not contain < or >");
        }
    }

    /**
     * Lists the files by their path in the skill, sorted, so that equal drafts give equal packages.
     *
     * @param root the root directory of the skill
     * @return the path of every file by its path in the skill, sorted
     * @throws IOException when the directory tree cannot be walked
     */
    private static Map<String, Path> collect(Path root) throws IOException {
        Map<String, Path> files = new TreeMap<>();
        SkillPackageLimits limits = new SkillPackageLimits();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                if (directory.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                // A Windows junction is no symbolic link for Java, but "other", and may lead out of the draft.
                boolean isSkipped = SKIPPED_NAMES.contains(directory.getFileName().toString())
                        || attributes.isOther() || !directory.toRealPath().startsWith(root);
                return isSkipped ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                String name = file.getFileName().toString();
                // In a worktree .git is a file.
                if (!attributes.isRegularFile() || SKIPPED_NAMES.contains(name) || name.endsWith(".pyc")) {
                    return FileVisitResult.CONTINUE;
                }
                String path = root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
                requireNoSecret(path);
                limits.addFile(path, attributes.size());
                files.put(path, file);
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    /**
     * {@code send_file_to_user} refuses these files; a package must not carry them past that check.
     *
     * @param path the path of the file that is checked
     */
    private static void requireNoSecret(String path) {
        for (String segment : path.toLowerCase(Locale.ROOT).split("/")) {
            if (segment.startsWith(".env") || ".ssh".equals(segment) || segment.endsWith(".pem")
                    || segment.endsWith(".key") || "apiconfig.json".equals(segment)) {
                throw SkillPackageErrors.unsafePath("The skill contains a private file; remove it", path);
            }
        }
    }

    private static byte[] compress(String name, Map<String, Path> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            byte[] buffer = new byte[BUFFER_BYTES];
            for (Map.Entry<String, Path> file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(name + "/" + file.getKey());
                entry.setTime(Files.getLastModifiedTime(file.getValue(), LinkOption.NOFOLLOW_LINKS).toMillis());
                zip.putNextEntry(entry);
                try (InputStream source = Files.newInputStream(file.getValue(), LinkOption.NOFOLLOW_LINKS)) {
                    for (int count = source.read(buffer); count >= 0; count = source.read(buffer)) {
                        zip.write(buffer, 0, count);
                        requireDeliverable(bytes.size());
                    }
                }
                zip.closeEntry();
            }
        }
        requireDeliverable(bytes.size());
        return bytes.toByteArray();
    }

    private static void requireDeliverable(long size) {
        if (size > MAX_PACKAGE_BYTES) {
            throw new SkillPackageException(SkillPackageErrors.FILE_TOO_LARGE, "The package is larger than "
                    + SkillPackageLimits.megabytes(MAX_PACKAGE_BYTES) + " MB and could not be delivered to the user. "
                    + "Remove large files from the skill.", null, null);
        }
    }

    private static void write(byte[] content, Path target) throws IOException {
        Path temporary = Files.createTempFile(target.toAbsolutePath().getParent(), ".jiuwenswarm-", ".tmp");
        try {
            Files.write(temporary, content);
            SkillPackageReader.check(temporary);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
