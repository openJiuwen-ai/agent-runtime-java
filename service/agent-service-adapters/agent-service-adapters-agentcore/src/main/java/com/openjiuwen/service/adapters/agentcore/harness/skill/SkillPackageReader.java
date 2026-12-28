/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Checks and unpacks a skill package from an untrusted source.
 *
 * @since 2026-12-23
 */
final class SkillPackageReader {
    private static final String VERSION_ARCHIVE = ".archive";
    private static final String MAC_RESOURCES = "__MACOSX";
    private static final String MAC_FOLDER_SETTINGS = ".DS_Store";
    private static final List<Charset> NAME_CHARSETS = Stream.of("UTF-8", "GB18030", "ISO-8859-1")
            .filter(Charset::isSupported).map(Charset::forName).toList();
    private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*", Pattern.DOTALL);

    // Windows drops trailing dots and spaces, so ".. " could become "..".
    private static final Pattern DOTS_AND_SPACES = Pattern.compile("[. ]+");
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int MAX_NAMED_SKILLS = 5;

    private SkillPackageReader() {
    }

    /**
     * Implements {@link SkillPackages#unpack(Path, Path)}.
     *
     * @param archive the package that is unpacked
     * @param stagingDirectory the directory that receives the files of the package
     * @return the directory that holds the unpacked skill
     */
    static Path unpack(Path archive, Path stagingDirectory) {
        try {
            SkillPackageLimits.checkPackedSize(Files.size(archive));
            try (ZipFile zip = open(archive)) {
                Contents contents = inspect(zip);
                Map<Entry, Path> targets = new LinkedHashMap<>();
                for (Entry entry : contents.entries()) {
                    targets.put(entry, target(stagingDirectory, entry.path()));
                }
                write(zip, targets);
                Path skill = stagingDirectory.resolve(contents.root());
                rewriteForAgentCore(skill.resolve(SkillPackages.SKILL_FILE));
                return skill;
            }
        } catch (IOException error) {
            throw SkillPackageErrors.causedBy(SkillPackageErrors.unusablePackage(reason(error)), error);
        }
    }

    /**
     * Runs every check that needs no unpacking, so that a package the agent made is known to be importable.
     *
     * @param archive the package that is checked
     * @throws IOException when the package cannot be read
     */
    static void check(Path archive) throws IOException {
        SkillPackageLimits.checkPackedSize(Files.size(archive));
        try (ZipFile zip = open(archive)) {
            inspect(zip);
        }
    }

    /**
     * Opens the archive, also when its names are not UTF-8. Chinese editions of Windows write them in the system code
     *       page without marking it. ISO 8859-1 accepts every other name, garbled as in Python.
     *
     * @param archive the package that is opened
     * @return the opened archive
     * @throws IOException when no charset can read the archive
     */
    private static ZipFile open(Path archive) throws IOException {
        ZipException first = null;
        for (Charset names : NAME_CHARSETS) {
            try {
                return new ZipFile(archive.toFile(), names);
            } catch (ZipException error) {
                first = first == null ? error : first;
            }
        }
        throw first;
    }

    private static Contents inspect(ZipFile zip) {
        SkillPackageLimits.checkEntries(zip.size());
        SkillPackageLimits declared = new SkillPackageLimits();
        Names names = new Names();
        List<Entry> entries = new ArrayList<>();
        for (ZipEntry zipEntry : Collections.list(zip.entries())) {
            String raw = zipEntry.getName().replace('\\', '/');
            List<String> segments = segments(raw);
            if (segments.isEmpty() || MAC_RESOURCES.equals(segments.get(0))
                    || MAC_FOLDER_SETTINGS.equals(segments.get(segments.size() - 1))) {
                continue;
            }
            SkillPackageLimits.checkDepth(segments.size());
            boolean isDirectory = raw.endsWith("/");
            String path = String.join("/", segments);
            if (isDirectory) {
                declared.addDirectory();
            } else {
                declared.addFile(path, zipEntry.getSize());
            }
            names.add(segments, isDirectory);
            entries.add(new Entry(zipEntry, path, isDirectory));
        }
        if (names.contains(List.of(VERSION_ARCHIVE))) {
            throw SkillPackageErrors.reservedArchive();
        }
        Entry manifest = manifest(entries);
        String prefix = manifest.path().substring(0, manifest.path().lastIndexOf('/') + 1);
        if (names.contains(List.of((prefix + VERSION_ARCHIVE).split("/")))) {
            throw SkillPackageErrors.reservedArchive();
        }
        List<Entry> skill = entries.stream().filter(entry -> entry.path().startsWith(prefix))
                // agent-core finds a skill by the exact name only.
                .map(entry -> entry.equals(manifest)
                        ? new Entry(entry.zipEntry(), prefix + SkillPackages.SKILL_FILE, false) : entry)
                .toList();
        return new Contents(prefix.isEmpty() ? "" : prefix.substring(0, prefix.length() - 1), skill);
    }

    private static List<String> segments(String raw) {
        if (raw.indexOf('\0') >= 0) {
            throw SkillPackageErrors.unsafePath("The package contains an invalid file name", raw);
        }
        if (raw.startsWith("/") || DRIVE.matcher(raw).matches()) {
            throw SkillPackageErrors.unsafePath("The package contains an absolute path", raw);
        }
        List<String> segments = new ArrayList<>();
        for (String segment : raw.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if (DOTS_AND_SPACES.matcher(segment).matches()) {
                throw SkillPackageErrors.unsafePath("The package contains a path that leaves its directory", raw);
            }
            segments.add(segment);
        }
        return segments;
    }

    /**
     * Finds the {@code SKILL.md} of the one skill in the package.
     *
     * @param entries the entries of the package
     * @return the entry of the {@code SKILL.md} that is the manifest of the skill
     * @throws SkillPackageException when the package holds no {@code SKILL.md}, or more than one skill
     */
    private static Entry manifest(List<Entry> entries) {
        List<Entry> candidates = entries.stream()
                .filter(entry -> !entry.isDirectory() && SkillPackages.SKILL_FILE.equals(entry.fileName())).toList();
        if (candidates.isEmpty()) {
            candidates = entries.stream().filter(entry -> !entry.isDirectory()
                    && SkillPackages.SKILL_FILE.equalsIgnoreCase(entry.fileName())).toList();
        }
        Set<String> directories = candidates.stream().map(Entry::parent).collect(Collectors.toSet());
        List<Entry> skills = candidates.stream().filter(entry -> !hasAncestorIn(entry.parent(), directories)).toList();
        if (skills.isEmpty()) {
            throw SkillPackageErrors.missingSkillMd();
        }
        if (skills.size() > 1) {
            String found = new TreeSet<>(skills.stream().map(Entry::parent).toList()).stream()
                    .limit(MAX_NAMED_SKILLS).map(SkillPackageErrors::shown).collect(Collectors.joining(", "));
            throw SkillPackageErrors.unusablePackage("it contains " + skills.size() + " skills (" + found
                    + "), import them one by one");
        }
        return skills.get(0);
    }

    private static boolean hasAncestorIn(String directory, Set<String> directories) {
        String current = directory;
        while (!current.isEmpty()) {
            current = current.substring(0, Math.max(current.lastIndexOf('/'), 0));
            if (directories.contains(current)) {
                return true;
            }
        }
        return false;
    }

    private static Path target(Path stagingDirectory, String path) {
        Path root = stagingDirectory.toAbsolutePath().normalize();
        Path target;
        try {
            target = root.resolve(path).normalize();
        } catch (InvalidPathException error) {
            throw SkillPackageErrors.causedBy(
                    SkillPackageErrors.unsafePath("The package contains an invalid file name", path), error);
        }
        if (!target.startsWith(root) || target.equals(root)) {
            throw SkillPackageErrors.unsafePath("The package contains a path that leaves its directory", path);
        }
        return target;
    }

    /**
     * Writes plain files and directories only: the target path of a symbolic link entry becomes file content.
     *
     * @param zip the archive whose entries are written
     * @param targets the target path of every entry that is written
     * @throws IOException when an entry cannot be written
     */
    private static void write(ZipFile zip, Map<Entry, Path> targets) throws IOException {
        SkillPackageLimits inflated = new SkillPackageLimits();
        for (Map.Entry<Entry, Path> target : targets.entrySet()) {
            if (target.getKey().isDirectory()) {
                Files.createDirectories(target.getValue());
            } else {
                Files.createDirectories(target.getValue().getParent());
                copy(zip, target.getKey(), target.getValue(), inflated);
            }
        }
    }

    private static void copy(ZipFile zip, Entry entry, Path target, SkillPackageLimits inflated) throws IOException {
        CRC32 checksum = new CRC32();
        try (InputStream source = zip.getInputStream(entry.zipEntry());
                OutputStream sink = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[BUFFER_BYTES];
            long size = 0L;
            for (int count = source.read(buffer); count >= 0; count = source.read(buffer)) {
                size += count;
                inflated.addInflated(entry.path(), size, count);
                checksum.update(buffer, 0, count);
                sink.write(buffer, 0, count);
            }
        }
        if (checksum.getValue() != entry.zipEntry().getCrc()) {
            throw new ZipException("the entry " + SkillPackageErrors.shown(entry.path()) + " is damaged");
        }
    }

    private static void rewriteForAgentCore(Path file) throws IOException {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (CharacterCodingException notText) {
            // readManifest reports this file with the matching code.
            return;
        }
        try {
            SkillFrontMatter.parse(text);
        } catch (SkillPackageException invalid) {
            // readManifest reports this file with the matching code.
            return;
        }
        String readable = SkillFrontMatter.readableForAgentCore(text);
        if (!readable.equals(text)) {
            Files.writeString(file, readable, StandardCharsets.UTF_8);
        }
    }

    private static String reason(IOException error) {
        // Other messages of the file system hold paths of the server.
        return error instanceof ZipException && error.getMessage() != null
                ? error.getMessage() : "it cannot be unpacked (" + error.getClass().getSimpleName() + ")";
    }

    /** The checked entries of the skill, {@code root} without a trailing slash and empty for the package root. */
    private record Contents(String root, List<Entry> entries) {
    }

    /** One entry with its cleaned path. */
    private record Entry(ZipEntry zipEntry, String path, boolean isDirectory) {
        String fileName() {
            return path.substring(path.lastIndexOf('/') + 1);
        }

        String parent() {
            return path.substring(0, Math.max(path.lastIndexOf('/'), 0));
        }
    }

    /**
     * The paths seen so far, compared the way the least precise supported file system does: macOS ignores case and
     * Unicode composition, Windows ignores case and trailing dots.
     */
    private static final class Names {
        private final Node root = new Node("", true);

        void add(List<String> segments, boolean isDirectory) {
            Node parent = root;
            for (int index = 0; index < segments.size(); index++) {
                boolean isLast = index == segments.size() - 1;
                Node node = new Node(segments.get(index), !isLast || isDirectory);
                Node known = parent.children.putIfAbsent(folded(node.spelling), node);
                if (known != null && !known.isSameDirectory(node)) {
                    throw SkillPackageErrors.unusablePackage("two entries share the name "
                            + SkillPackageErrors.shown(String.join("/", segments.subList(0, index + 1))));
                }
                parent = known == null ? node : known;
            }
        }

        boolean contains(List<String> segments) {
            Node node = root;
            for (String segment : segments) {
                node = node == null ? null : node.children.get(folded(segment));
            }
            return node != null;
        }

        private static String folded(String segment) {
            String folded = Normalizer.normalize(segment, Normalizer.Form.NFC).toUpperCase(Locale.ROOT)
                    .toLowerCase(Locale.ROOT);
            int end = folded.length();
            while (end > 0 && (folded.charAt(end - 1) == '.' || folded.charAt(end - 1) == ' ')) {
                end--;
            }
            return folded.substring(0, end);
        }

        /** One path segment in the spelling of its first entry. */
        private static final class Node {
            private final String spelling;
            private final boolean isDirectory;
            private final Map<String, Node> children = new HashMap<>();

            Node(String spelling, boolean isDirectory) {
                this.spelling = spelling;
                this.isDirectory = isDirectory;
            }

            boolean isSameDirectory(Node other) {
                return isDirectory && other.isDirectory && spelling.equals(other.spelling);
            }
        }
    }
}
