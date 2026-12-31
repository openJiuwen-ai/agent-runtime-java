/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Accepts the packages the upload endpoint of the Python WebUI stored.
 *
 * <p>The client names a path on this server, so only the place the endpoint writes to is accepted:
 * {@code <temp>/jiuwenswarm_skill_upload_<random>/<file>}, or {@code <temp>/jiuwenswarm_skill_upload/<file>} from the
 * development server.
 *
 * @since 2026-12-23
 */
public final class UploadedPackages {
    private static final String DIRECTORY_PREFIX = "jiuwenswarm_skill_upload";
    private static final String INVALID_PACKAGE = "SKILL_INVALID_PACKAGE";

    private final Collection<Path> temporaryDirectories;

    /**
     * Creates the check.
     *
     * @param temporaryDirectories directories the endpoint may use as system temporary directory
     */
    UploadedPackages(Collection<Path> temporaryDirectories) {
        this.temporaryDirectories = List.copyOf(temporaryDirectories);
    }

    /**
     * Creates the check for this machine. Python and Node.js honour environment variables that Java ignores on Linux.
     *
     * @param environment environment lookup
     * @return the check
     */
    public static UploadedPackages of(Function<String, String> environment) {
        List<Path> directories = new ArrayList<>(List.of(Path.of(System.getProperty("java.io.tmpdir"))));
        Stream.of("TMPDIR", "TEMP", "TMP").map(environment).filter(value -> value != null && !value.isBlank())
                .map(Path::of).filter(Path::isAbsolute).forEach(directories::add);
        return new UploadedPackages(directories);
    }

    /**
     * Checks an uploaded package.
     *
     * @param text path named by the client
     * @return the real path of the package
     * @throws SkillPackageException when it is not an uploaded zip file
     */
    Path accept(String text) {
        if (text.isBlank()) {
            throw invalid("The path of the uploaded file is missing", "uploadMissingPath", null);
        }
        Path requested = parse(text);
        // The place is checked before the file, so that the answer does not tell whether an unrelated file exists.
        if (!isUploadPlace(requested)) {
            throw unsafe();
        }
        Path file;
        try {
            file = requested.toRealPath();
        } catch (IOException ignored) {
            throw invalid("The uploaded file does not exist: " + text, "uploadFileMissing", Map.of("path", text));
        }
        if (!isUploadPlace(file)) {
            throw unsafe();
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw invalid("The upload is not a file", "uploadMustBeFile", null);
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".skill") || name.endsWith(".skill.zip")) {
            throw invalid("Only .zip files are accepted", "uploadSkillZipRejected", null);
        }
        if (!name.endsWith(".zip")) {
            throw invalid("Only .zip files are accepted", "uploadZipOnly", null);
        }
        return file;
    }

    private static Path parse(String text) {
        try {
            return Path.of(text).normalize();
        } catch (InvalidPathException ignored) {
            throw unsafe();
        }
    }

    private boolean isUploadPlace(Path file) {
        Path directory = file.getParent();
        if (!file.isAbsolute() || directory == null || directory.getFileName() == null
                || !directory.getFileName().toString().startsWith(DIRECTORY_PREFIX)) {
            return false;
        }
        return temporaryDirectories.stream().anyMatch(temporary -> isSameDirectory(temporary, directory.getParent()));
    }

    private static boolean isSameDirectory(Path left, Path right) {
        try {
            return left.toRealPath().equals(right.toRealPath());
        } catch (IOException ignored) {
            // A directory that does not exist holds no upload.
            return false;
        }
    }

    private static SkillPackageException invalid(String message, String key, Map<String, Object> params) {
        return new SkillPackageException(INVALID_PACKAGE, message, "skills.errors." + key, params);
    }

    private static SkillPackageException unsafe() {
        return new SkillPackageException(SkillFiles.CODE_UNSAFE_PATH, "The path is not an uploaded file",
                "skills.errors.uploadUnsafePath", Map.of("reason", "place"));
    }
}
