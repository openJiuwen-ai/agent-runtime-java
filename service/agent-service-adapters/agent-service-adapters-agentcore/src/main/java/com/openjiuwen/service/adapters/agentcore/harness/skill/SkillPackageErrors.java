/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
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

    /** The package cannot be used for the given reason. */
    static SkillPackageException unusablePackage(String reason) {
        return new SkillPackageException(INVALID_PACKAGE, "The skill package cannot be used: " + reason,
                KEY_PREFIX + "uploadUnpackFailed", Map.of("error", reason));
    }

    /** The package or directory holds no {@code SKILL.md}. */
    static SkillPackageException missingSkillMd() {
        return new SkillPackageException(INVALID_PACKAGE, "SKILL.md was not found; this is not a skill.",
                KEY_PREFIX + "uploadMissingSkillMd", null);
    }

    /** An entry name is not acceptable. */
    static SkillPackageException unsafePath(String reason, String entryName) {
        return new SkillPackageException(UNSAFE_PATH, reason + ": " + shown(entryName),
                KEY_PREFIX + "uploadUnsafePath", null);
    }

    /** The package brings its own version archive. */
    static SkillPackageException reservedArchive() {
        return new SkillPackageException(RESERVED_PATH, "A skill package must not contain a root-level .archive entry.",
                KEY_PREFIX + "reservedArchivePath", null);
    }

    /** A limit is exceeded; {@code key} is the last part of the translation key. */
    static SkillPackageException tooLarge(String message, String key, Map<String, Object> params) {
        return new SkillPackageException(FILE_TOO_LARGE, message, KEY_PREFIX + key, params);
    }

    /** The front matter as a whole cannot be read; {@code key} is the last part of the translation key. */
    static SkillPackageException frontMatter(String message, String key) {
        return new SkillPackageException(INVALID_METADATA, message, KEY_PREFIX + key, null);
    }

    /** The front matter is readable but a value is not acceptable. */
    static SkillPackageException invalidMetadata(String reason) {
        return new SkillPackageException(INVALID_METADATA, "Invalid skill metadata: " + reason,
                KEY_PREFIX + "invalidMetadata", Map.of("error", reason));
    }

    /** Keeps the original failure for the log; the public constructor has no parameter for it. */
    static SkillPackageException causedBy(SkillPackageException failure, Exception cause) {
        failure.initCause(cause);
        return failure;
    }

    /** Makes a name from an untrusted package safe to print. */
    static String shown(String name) {
        String printable = name.replaceAll("\\p{Cntrl}", "?");
        return printable.length() <= MAX_SHOWN_NAME ? printable : printable.substring(0, MAX_SHOWN_NAME) + "...";
    }
}
