/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * File-backed {@link ProjectStore} using the {@code projects.json} layout the Python kernel uses.
 *
 * <p>The registry is shared with the Python kernel (design D9, D14): both processes read and write the
 * same file, so every write replaces the file atomically and leaves unknown fields of an entry in place.
 * Every operation takes a JVM lock and then an OS lock on {@code projects.json.lock}, a separate file
 * next to the registry, because the other process may hold the registry at any time.
 *
 * @since 2026-12-21
 */
public final class FileProjectStore implements ProjectStore {

    private static final int VERSION = 1;
    private static final int MAX_NAME_LENGTH = 200;
    private static final Pattern PROJECT_ID = Pattern.compile("^proj_[0-9a-f]{8}$");
    private static final Set<Character> ILLEGAL_NAME_CHARACTERS = Set.of(
            '<', '>', ':', '"', '/', '\\', '|', '?', '*');
    private static final Set<String> RESERVED_NAMES = reservedNames();
    private static final Map<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final Path dataFile;
    private final Path lockFile;
    private final Path workspaceRoot;
    private final ObjectMapper mapper;
    private final SecureRandom random;

    /**
     * Opens the registry at an explicit data file and workspace root.
     *
     * @param dataFile the {@code projects.json} file
     * @param workspaceRoot directory a project without an explicit directory is created under
     */
    public FileProjectStore(Path dataFile, Path workspaceRoot) {
        this(dataFile, workspaceRoot, new ObjectMapper());
    }

    /**
     * Opens the registry with a caller-supplied JSON mapper.
     *
     * @param dataFile the {@code projects.json} file
     * @param workspaceRoot directory a project without an explicit directory is created under
     * @param mapper JSON mapper used for the registry file
     */
    public FileProjectStore(Path dataFile, Path workspaceRoot, ObjectMapper mapper) {
        this.mapper = mapper;
        this.random = new SecureRandom();
        try {
            Path normalized = dataFile.toAbsolutePath().normalize();
            Path parent = normalized.getParent();
            if (parent == null) {
                throw new IllegalArgumentException("projects file must have a parent directory");
            }
            Files.createDirectories(parent);
            Path canonicalParent = parent.toRealPath();
            this.dataFile = canonicalParent.resolve(normalized.getFileName()).normalize();
            this.lockFile = canonicalParent.resolve(normalized.getFileName() + ".lock").normalize();
            Path workspace = workspaceRoot.toAbsolutePath().normalize();
            Files.createDirectories(workspace);
            this.workspaceRoot = workspace.toRealPath();
            rejectSymbolicLink(dataFile);
            rejectSymbolicLink(lockFile);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize project store at " + dataFile, e);
        }
    }

    /**
     * Returns the canonical registry file.
     *
     * @return the canonical registry file
     */
    public Path dataFile() {
        return dataFile;
    }

    @Override
    public List<ProjectMetadata> list(boolean shouldIncludeHidden) {
        return withLock(projects -> projects.stream()
                .filter(project -> shouldIncludeHidden || !project.isHidden())
                .sorted(Comparator.comparingInt(ProjectMetadata::pinOrder)
                        .thenComparing(ProjectMetadata::projectId))
                .toList());
    }

    @Override
    public Optional<ProjectMetadata> get(String projectId) {
        validateProjectId(projectId);
        return withLock(projects -> findById(projects, projectId));
    }

    @Override
    public ProjectCreateResult createOrRestore(String name, String projectDir, String workMode) {
        String normalizedName = validateName(name);
        String normalizedMode = validateWorkMode(workMode);
        // An explicit directory is checked before the registry is read, so a bad path fails fast. A
        // generated directory is created inside the lock instead, after the registry was read: a corrupt
        // registry, or a request that ends in a conflict, must leave nothing behind on disk.
        boolean isExplicit = projectDir != null && !projectDir.isBlank();
        String explicitDirectory = isExplicit
                ? resolveProjectDirectory(normalizedName, projectDir, normalizedMode) : "";
        return mutate(projects -> {
            String generated = isExplicit ? ""
                    : realPathIfPresent(generatedDirectory(normalizedName, normalizedMode));
            ProjectMetadata pathMatch = projects.stream()
                    .filter(project -> project.workMode().equals(normalizedMode))
                    .filter(project -> !project.projectDir().isEmpty())
                    .filter(project -> isExplicit
                            ? project.projectDir().equals(explicitDirectory)
                            : !generated.isEmpty() && project.projectDir().equals(generated))
                    .findFirst().orElse(null);
            boolean isDuplicateName = projects.stream()
                    .filter(project -> project != pathMatch)
                    .anyMatch(project -> project.workMode().equals(normalizedMode)
                            && project.name().equals(normalizedName));
            if (isDuplicateName) {
                throw new ProjectStoreException("CONFLICT", "project name already exists");
            }
            double now = now();
            if (pathMatch != null) {
                if (!pathMatch.isHidden()) {
                    throw new ProjectStoreException("CONFLICT", "project_dir already exists");
                }
                ProjectMetadata restored = pathMatch.withHidden(false, now).withName(normalizedName, now);
                replace(projects, restored);
                return new ProjectCreateResult(restored, true);
            }
            String directory = isExplicit ? explicitDirectory
                    : resolveProjectDirectory(normalizedName, projectDir, normalizedMode);
            ProjectMetadata created = new ProjectMetadata(generateId(projects), normalizedName,
                    directory, false, 0, false, now, now, normalizedMode, Map.of(), Map.of());
            projects.add(created);
            return new ProjectCreateResult(created, false);
        });
    }

    @Override
    public Optional<ProjectMetadata> rename(String projectId, String name) {
        rejectDefaultProject(projectId, "renamed");
        validateProjectId(projectId);
        String normalizedName = validateName(name);
        return mutate(projects -> {
            ProjectMetadata current = findById(projects, projectId).orElse(null);
            if (current == null || current.isHidden()) {
                return Optional.empty();
            }
            boolean isDuplicate = projects.stream().anyMatch(project -> !project.projectId().equals(projectId)
                    && project.workMode().equals(current.workMode()) && project.name().equals(normalizedName));
            if (isDuplicate) {
                throw new ProjectStoreException("CONFLICT", "project name already exists");
            }
            ProjectMetadata updated = current.withName(normalizedName, now());
            replace(projects, updated);
            return Optional.of(updated);
        });
    }

    @Override
    public Optional<ProjectMetadata> pin(String projectId, boolean isPinned) {
        rejectDefaultProject(projectId, "pinned");
        validateProjectId(projectId);
        return mutate(projects -> {
            ProjectMetadata current = findById(projects, projectId).orElse(null);
            if (current == null || current.isHidden()) {
                return Optional.empty();
            }
            double now = now();
            ProjectMetadata changed = current.withPin(isPinned, isPinned ? 1 : 0, now);
            replace(projects, changed);
            // The newly pinned project takes the first place; every other pinned project moves one down.
            boolean isNewlyPinned = isPinned && !current.isPinned();
            List<ProjectMetadata> pinnedProjects = projects.stream().filter(ProjectMetadata::isPinned)
                    .sorted(Comparator
                            .comparingInt((ProjectMetadata project) -> isNewlyPinned
                                    && project.projectId().equals(projectId) ? 0 : project.pinOrder())
                            .thenComparing(ProjectMetadata::projectId))
                    .toList();
            int order = 1;
            ProjectMetadata result = changed;
            for (ProjectMetadata project : pinnedProjects) {
                ProjectMetadata updated = project.withPin(true, order++, now);
                replace(projects, updated);
                if (updated.projectId().equals(projectId)) {
                    result = updated;
                }
            }
            return Optional.of(result);
        });
    }

    @Override
    public Optional<ProjectMetadata> hide(String projectId) {
        rejectDefaultProject(projectId, "removed");
        validateProjectId(projectId);
        return mutate(projects -> {
            ProjectMetadata current = findById(projects, projectId).orElse(null);
            if (current == null) {
                return Optional.empty();
            }
            if (current.isHidden()) {
                return Optional.of(current);
            }
            ProjectMetadata hidden = current.withHidden(true, now());
            replace(projects, hidden);
            compactPins(projects);
            return Optional.of(hidden);
        });
    }

    @Override
    public Optional<ProjectMetadata> restore(String projectId) {
        rejectDefaultProject(projectId, "restored");
        validateProjectId(projectId);
        return mutate(projects -> {
            ProjectMetadata current = findById(projects, projectId).orElse(null);
            if (current == null) {
                return Optional.empty();
            }
            if (!current.isHidden()) {
                throw new ProjectStoreException("CONFLICT", "project is not hidden");
            }
            boolean isDuplicate = projects.stream().anyMatch(project -> !project.projectId().equals(projectId)
                    && project.workMode().equals(current.workMode()) && project.name().equals(current.name()));
            if (isDuplicate) {
                throw new ProjectStoreException("CONFLICT", "project name already exists");
            }
            ProjectMetadata restored = current.withHidden(false, now());
            replace(projects, restored);
            return Optional.of(restored);
        });
    }

    private <T> T mutate(Function<List<ProjectMetadata>, T> operation) {
        return withLock(projects -> {
            T result = operation.apply(projects);
            write(projects);
            return result;
        });
    }

    private <T> T withLock(Function<List<ProjectMetadata>, T> operation) {
        rejectSymbolicLink(dataFile);
        rejectSymbolicLink(lockFile);
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(lockFile, ignored -> new ReentrantLock());
        jvmLock.lock();
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            return operation.apply(read());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to lock project store " + lockFile, e);
        } finally {
            jvmLock.unlock();
        }
    }

    private List<ProjectMetadata> read() {
        if (!Files.exists(dataFile, LinkOption.NOFOLLOW_LINKS)) {
            return new ArrayList<>();
        }
        rejectSymbolicLink(dataFile);
        try {
            Map<String, Object> root = mapper.readValue(Files.readString(dataFile, StandardCharsets.UTF_8), MAP_TYPE);
            Object rawProjects = root == null ? null : root.get("projects");
            if (!(rawProjects instanceof List<?> list)) {
                throw new IllegalStateException("Invalid projects.json: projects must be an array");
            }
            List<ProjectMetadata> projects = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) {
                    throw new IllegalStateException("Invalid projects.json: project must be an object");
                }
                Map<String, Object> value = new LinkedHashMap<>();
                raw.forEach((key, field) -> value.put(String.valueOf(key), field));
                ProjectMetadata project = ProjectMetadata.fromMap(value);
                validateProjectId(project.projectId());
                if (!ids.add(project.projectId())) {
                    throw new IllegalStateException("Invalid projects.json: duplicate project_id");
                }
                projects.add(project);
            }
            return projects;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read projects.json at " + dataFile, e);
        }
    }

    private void write(List<ProjectMetadata> projects) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", VERSION);
        root.put("projects", projects.stream().map(ProjectMetadata::toMap).toList());
        try {
            Path temporary = Files.createTempFile(dataFile.getParent(), ".projects-", ".tmp");
            try {
                byte[] content = (mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n")
                        .getBytes(StandardCharsets.UTF_8);
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    channel.write(ByteBuffer.wrap(content));
                    channel.force(true);
                }
                try {
                    Files.move(temporary, dataFile, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, dataFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write projects.json at " + dataFile, e);
        }
    }

    private String resolveProjectDirectory(String name, String projectDir, String workMode) {
        Path directory;
        if (projectDir == null || projectDir.isBlank()) {
            directory = generatedDirectory(name, workMode);
            if (!directory.startsWith(workspaceRoot)) {
                throw new ProjectStoreException("BAD_REQUEST", "project directory escapes workspace root");
            }
            try {
                Files.createDirectories(directory);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create project directory " + directory, e);
            }
        } else {
            directory = Path.of(projectDir.strip());
            if (!directory.isAbsolute()) {
                throw new ProjectStoreException("BAD_REQUEST", "project_dir must be an absolute path");
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
                throw new ProjectStoreException("PROJECT_DIR_MISSING", "project directory does not exist");
            }
        }
        try {
            return directory.toRealPath().toString();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to resolve project directory " + directory, e);
        }
    }

    /**
     * The directory a project without an explicit one gets: {@code <workspace>/<work_mode>/<name>}.
     *
     * @param name the name of the project
     * @param workMode the work mode of the project
     * @return the directory the project gets when it names no explicit one
     */
    private Path generatedDirectory(String name, String workMode) {
        return workspaceRoot.resolve(workMode).resolve(name).normalize();
    }

    /**
     * The canonical path of a directory that already exists, empty when it does not.
     *
     * @param directory the directory whose canonical path is read
     * @return the canonical path of the directory, or an empty string when it does not exist
     */
    private static String realPathIfPresent(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try {
            return directory.toRealPath().toString();
        } catch (IOException e) {
            return "";
        }
    }

    private String generateId(List<ProjectMetadata> projects) {
        Set<String> ids = new HashSet<>();
        projects.forEach(project -> ids.add(project.projectId()));
        byte[] bytes = new byte[4];
        String candidate;
        do {
            random.nextBytes(bytes);
            candidate = "proj_" + HexFormat.of().formatHex(bytes);
        } while (ids.contains(candidate));
        return candidate;
    }

    private static String validateName(String name) {
        String normalized = name == null ? "" : name.strip();
        if (normalized.isEmpty()) {
            throw new ProjectStoreException("BAD_REQUEST", "project name is required");
        }
        if (normalized.length() > MAX_NAME_LENGTH) {
            throw new ProjectStoreException("BAD_REQUEST", "project name is too long (max 200)");
        }
        for (char character : normalized.toCharArray()) {
            if (ILLEGAL_NAME_CHARACTERS.contains(character)) {
                throw new ProjectStoreException("BAD_REQUEST", "project name contains illegal characters");
            }
        }
        String upper = normalized.toUpperCase(Locale.ROOT).replaceAll("[. ]+$", "");
        if (upper.isEmpty() || RESERVED_NAMES.contains(upper)) {
            throw new ProjectStoreException("BAD_REQUEST", "project name is reserved or invalid");
        }
        return normalized;
    }

    private static String validateWorkMode(String workMode) {
        String normalized = workMode == null ? "" : workMode.strip().toLowerCase(Locale.ROOT);
        if (!WorkMode.SUPPORTED_WORK_MODES.contains(normalized)) {
            throw new ProjectStoreException("BAD_REQUEST", "invalid work_mode");
        }
        return normalized;
    }

    private static void validateProjectId(String projectId) {
        if (projectId == null || !PROJECT_ID.matcher(projectId).matches()) {
            throw new ProjectStoreException("BAD_REQUEST", "invalid project_id");
        }
    }

    private static void rejectDefaultProject(String projectId, String action) {
        if (WorkMode.isDefaultProjectId(projectId)) {
            throw new ProjectStoreException("FORBIDDEN", "default project cannot be " + action);
        }
    }

    private static Optional<ProjectMetadata> findById(List<ProjectMetadata> projects, String projectId) {
        return projects.stream().filter(project -> project.projectId().equals(projectId)).findFirst();
    }

    private static void replace(List<ProjectMetadata> projects, ProjectMetadata replacement) {
        for (int index = 0; index < projects.size(); index++) {
            if (projects.get(index).projectId().equals(replacement.projectId())) {
                projects.set(index, replacement);
                return;
            }
        }
        projects.add(replacement);
    }

    private static void compactPins(List<ProjectMetadata> projects) {
        List<ProjectMetadata> pinned = projects.stream().filter(ProjectMetadata::isPinned)
                .sorted(Comparator.comparingInt(ProjectMetadata::pinOrder)
                        .thenComparing(ProjectMetadata::projectId))
                .toList();
        int order = 1;
        double now = now();
        for (ProjectMetadata project : pinned) {
            replace(projects, project.withPin(true, order++, now));
        }
    }

    private static Set<String> reservedNames() {
        Set<String> names = new HashSet<>(Set.of("CON", "PRN", "AUX", "NUL"));
        for (int index = 1; index <= 9; index++) {
            names.add("COM" + index);
            names.add("LPT" + index);
        }
        return Set.copyOf(names);
    }

    private static double now() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private static void rejectSymbolicLink(Path path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)) {
            throw new ProjectStoreException("BAD_REQUEST", "symbolic links are not allowed in the project store");
        }
    }
}
