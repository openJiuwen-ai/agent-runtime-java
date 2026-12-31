/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The skill package format: validation, safe unpacking and packing.
 *
 * <p>The import RPCs and the {@code package_skill} tool share this class, so a package the agent produced can always
 * be saved. Nothing here names an agent-core type; the AgentServer may use it directly.
 *
 * @since 2026-12-23
 */
public final class SkillPackages {
    /** File that makes a directory a skill. */
    static final String SKILL_FILE = "SKILL.md";

    private static final int MAX_NAME_LENGTH = 128;
    private static final Pattern FORBIDDEN_IN_NAME = Pattern.compile("[<>:\"|?*,;/\\\\\\x00-\\x1F\\x7F]");
    private static final Pattern WINDOWS_DEVICE = Pattern.compile("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])");

    private SkillPackages() {
    }

    /**
     * Reads and validates the {@code SKILL.md} at the root of a skill directory.
     *
     * @param skillDirectory directory holding {@code SKILL.md}
     * @return the manifest
     * @throws SkillPackageException when the file is missing or its front matter is invalid
     */
    public static SkillManifest readManifest(Path skillDirectory) {
        return readManifest(skillDirectory, SkillFrontMatter::parse);
    }

    /**
     * Reads the {@code SKILL.md} of a skill that a source or an administrator published, or that is installed. Such a
     * skill need not have a description; everything else is checked as in {@link #readManifest(Path)}.
     *
     * @param skillDirectory directory holding {@code SKILL.md}
     * @return the manifest, with an empty description when the front matter has none
     * @throws SkillPackageException when the file is missing or its front matter is invalid
     * @since 2026-12-29
     */
    public static SkillManifest readPublishedManifest(Path skillDirectory) {
        return readManifest(skillDirectory, SkillFrontMatter::parsePublished);
    }

    private static SkillManifest readManifest(Path skillDirectory, Function<String, SkillManifest> parser) {
        Path file = skillDirectory.resolve(SKILL_FILE);
        if (!Files.isRegularFile(file)) {
            throw SkillPackageErrors.missingSkillMd();
        }
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (CharacterCodingException error) {
            throw SkillPackageErrors.causedBy(SkillPackageErrors.invalidMetadata("SKILL.md is not UTF-8 text"), error);
        } catch (IOException error) {
            throw SkillPackageErrors.causedBy(SkillPackageErrors.invalidMetadata("SKILL.md cannot be read"), error);
        }
        SkillManifest manifest = parser.apply(text);
        if (manifest.frontMatter().get("kind") instanceof String kind && "skillpack".equalsIgnoreCase(kind.strip())) {
            throw new SkillPackageException(SkillPackageErrors.OPERATION_UNSUPPORTED,
                    "Skill packs are not supported.", null, null);
        }
        return manifest;
    }

    /**
     * Reads the front matter of a file that need not be a valid skill, for example {@code skill_display.md}.
     *
     * @param text the file content
     * @return the entries as YAML values
     * @throws SkillPackageException when the front matter is missing or no YAML mapping
     */
    public static Map<String, Object> readFrontMatter(String text) {
        return SkillFrontMatter.entries(text);
    }

    /**
     * Reads a {@code SKILL.md} the way agent-core does, line by line. The result differs from YAML, for example for a
     * value with a comment, and agent-core filters disabled skills by the name found here.
     *
     * @param text the file content
     * @return the values by key, empty without a front matter
     */
    public static Map<String, String> readAsAgentCore(String text) {
        return SkillFrontMatter.agentCoreView(text);
    }

    /**
     * Refuses a package file above the size limit. {@link #unpack(Path, Path)} checks this, too; a caller that copies
     * the file first asks before the copy.
     *
     * @param archive the package
     * @throws IOException when the file cannot be read
     * @throws SkillPackageException when it is too large
     */
    public static void checkPackedSize(Path archive) throws IOException {
        SkillPackageLimits.checkPackedSize(Files.size(archive));
    }

    /**
     * Checks a skill name against the rules of the product: one path segment, at most 128 characters.
     *
     * <p>Letters of any script, digits, spaces, dots, dashes and underscores are allowed. Two rules deviate from
     * Python, which accepts these names: a leading underscore is refused because the product never lists such a
     * skill, and comma and semicolon are refused because agent-core splits skill names at both characters, so the
     * skill could not be disabled and might not be found.
     *
     * @param name the name
     * @throws SkillPackageException when the name is not acceptable
     */
    public static void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw SkillPackageErrors.invalidMetadata("the skill name is empty");
        }
        if (name.codePointCount(0, name.length()) > MAX_NAME_LENGTH) {
            throw SkillPackageErrors.invalidMetadata("the skill name is longer than " + MAX_NAME_LENGTH
                    + " characters");
        }
        String stem = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        if (!name.equals(name.strip()) || name.startsWith(".") || name.startsWith("_") || name.endsWith(".")
                || FORBIDDEN_IN_NAME.matcher(name).find()
                || WINDOWS_DEVICE.matcher(stem).matches()) {
            throw SkillPackageErrors.invalidMetadata("invalid skill name: " + SkillPackageErrors.shown(name));
        }
    }

    /**
     * Unpacks a zip package without letting any entry leave the staging directory.
     *
     * <p>Every entry is checked before the first file is written. Only the directory of the skill is unpacked; what
     * lies beside it is left out. Name and description of the unpacked {@code SKILL.md} are put on one line each when
     * agent-core could not read them otherwise; the package itself is not changed. The front matter is not validated
     * here, see {@link #readManifest(Path)}. After a failure the staging directory may hold some of the files; the
     * caller owns and removes it.
     *
     * @param archive the package, {@code .zip} or {@code .skill}
     * @param stagingDirectory existing empty directory that receives the files
     * @return the directory inside the staging directory that holds {@code SKILL.md}
     * @throws SkillPackageException when the package is unsafe, too large, unreadable or holds no skill
     */
    public static Path unpack(Path archive, Path stagingDirectory) {
        return SkillPackageReader.unpack(archive, stagingDirectory);
    }

    /**
     * Validates a drafted skill and writes it as {@code <name>.skill}.
     *
     * <p>An existing package of the same name is replaced. Build products, {@code .git} and symbolic links are left
     * out.
     *
     * @param skillDirectory directory holding {@code SKILL.md}
     * @param targetDirectory directory that receives the package
     * @return the package file
     * @throws SkillPackageException when the draft is invalid or the package would be too large
     */
    public static Path pack(Path skillDirectory, Path targetDirectory) {
        return SkillPackageWriter.pack(skillDirectory, targetDirectory);
    }
}
