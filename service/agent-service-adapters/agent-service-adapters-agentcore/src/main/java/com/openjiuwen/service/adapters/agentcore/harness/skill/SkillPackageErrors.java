/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.util.Map;

/**
 * The failures of the package format, with the codes and translation keys the WebUI knows.
 *
 * <p>The messages reach the model through {@code package_skill} and the user through the import RPCs, so they name
 * the offending entry but never a path of the server.
 *
 * @since 2026-12-23
 */
final class SkillPackageErrors {
    static final String INVALID_PACKAGE = "SKILL_INVALID_PACKAGE";
    static final String INVALID_METADATA = "SKILL_INVALID_METADATA";
    static final String FILE_TOO_LARGE = "SKILL_FILE_TOO_LARGE";
    static final String UNSAFE_PATH = "SKILL_UNSAFE_PATH";
    static final String RESERVED_PATH = "SKILL_RESERVED_PATH";
    static final String OPERATION_UNSUPPORTED = "SKILL_OPERATION_UNSUPPORTED";

    private static final String KEY_PREFIX = "skills.errors.";
    private static final int MAX_SHOWN_NAME = 200;

    private SkillPackageErrors() {
    }

    /**
     * The package cannot be used for the given reason.
     *
     * @param reason the reason why the package cannot be used
     * @return the exception to throw
     */
    static SkillPackageException unusablePackage(String reason) {
        return new SkillPackageException(INVALID_PACKAGE, "The skill package cannot be used: " + reason,
                KEY_PREFIX + "uploadUnpackFailed", Map.of("error", reason));
    }

    /**
     * The package or directory holds no {@code SKILL.md}.
     *
     * @return the exception to throw
     */
    static SkillPackageException missingSkillMd() {
        return new SkillPackageException(INVALID_PACKAGE, "SKILL.md was not found; this is not a skill.",
                KEY_PREFIX + "uploadMissingSkillMd", null);
    }

    /**
     * An entry name is not acceptable.
     *
     * @param reason the reason why the entry name is not acceptable
     * @param entryName the name of the entry that is not acceptable
     * @return the exception to throw
     */
    static SkillPackageException unsafePath(String reason, String entryName) {
        return new SkillPackageException(UNSAFE_PATH, reason + ": " + shown(entryName),
                KEY_PREFIX + "uploadUnsafePath", null);
    }

    /**
     * An entry has a name no file can have; the parameter tells it from a path that leaves the package.
     *
     * @param entryName the name of the entry as the package gives it
     * @return the exception to throw
     */
    static SkillPackageException invalidFileName(String entryName) {
        return new SkillPackageException(UNSAFE_PATH, "The package contains an invalid file name: " + shown(entryName),
                KEY_PREFIX + "uploadUnsafePath", Map.of("reason", "file_name"));
    }

    /**
     * The package brings its own version archive.
     *
     * @return the exception to throw
     */
    static SkillPackageException reservedArchive() {
        return new SkillPackageException(RESERVED_PATH, "A skill package must not contain a root-level .archive entry.",
                KEY_PREFIX + "reservedArchivePath", null);
    }

    /**
     * A limit is exceeded; {@code key} is the last part of the translation key.
     *
     * @param message the text that describes the exceeded limit
     * @param key the last part of the translation key
     * @param params the values the translation inserts
     * @return the exception to throw
     */
    static SkillPackageException tooLarge(String message, String key, Map<String, Object> params) {
        return new SkillPackageException(FILE_TOO_LARGE, message, KEY_PREFIX + key, params);
    }

    /**
     * The front matter as a whole cannot be read; {@code key} is the last part of the translation key.
     *
     * @param message the text that describes what cannot be read
     * @param key the last part of the translation key
     * @return the exception to throw
     */
    static SkillPackageException frontMatter(String message, String key) {
        return new SkillPackageException(INVALID_METADATA, message, KEY_PREFIX + key, null);
    }

    /**
     * The front matter is readable but a value is not acceptable.
     *
     * @param reason the reason why the value is not acceptable
     * @return the exception to throw
     */
    static SkillPackageException invalidMetadata(String reason) {
        return new SkillPackageException(INVALID_METADATA, "Invalid skill metadata: " + reason,
                KEY_PREFIX + "invalidMetadata", Map.of("error", reason));
    }

    /**
     * Keeps the original failure for the log; the public constructor has no parameter for it.
     *
     * @param failure the original failure that is kept
     * @param cause the exception that caused the failure
     * @return the exception to throw
     */
    static SkillPackageException causedBy(SkillPackageException failure, Exception cause) {
        failure.initCause(cause);
        return failure;
    }

    /**
     * Makes a name from an untrusted package safe to print.
     *
     * @param name the name from an untrusted package
     * @return the name safe to print
     */
    static String shown(String name) {
        String printable = name.replaceAll("\\p{Cntrl}", "?");
        return printable.length() <= MAX_SHOWN_NAME ? printable : printable.substring(0, MAX_SHOWN_NAME) + "...";
    }
}
