/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.file;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipFile;

/**
 * Recognises delivered files that are skill packages, by the rule of the Python product's
 * {@code looks_like_skill_package}. The rule only decides how the WebUI shows the file; the import validates it.
 *
 * @since 2026-12-23
 */
public final class SkillPackageFiles {

    private static final Logger log = LoggerFactory.getLogger(SkillPackageFiles.class);

    private SkillPackageFiles() {
    }

    /**
     * Tells whether a file looks like a skill package. Only the directory of an archive is read, not its content.
     *
     * @param file the delivered file
     * @return {@code true} for {@code .skill} and {@code .skill.zip}, and for a {@code .zip} with {@code SKILL.md} at
     *         the root or one level down; {@code false} when the archive cannot be read
     */
    public static boolean isSkillPackage(Path file) {
        Path fileName = file.getFileName();
        String name = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".skill") || name.endsWith(".skill.zip")) {
            return true;
        }
        if (!name.endsWith(".zip") || !Files.isRegularFile(file)) {
            return false;
        }
        // Entry names without the UTF-8 flag have an unknown encoding. This one accepts every byte and keeps ASCII.
        try (ZipFile archive = new ZipFile(file.toFile(), StandardCharsets.ISO_8859_1)) {
            return archive.stream().anyMatch(entry -> isSkillManifest(entry.getName()));
        } catch (IOException | IllegalArgumentException unreadable) {
            log.warn("The delivered archive cannot be read, it is not offered as a skill package", unreadable);
            return false;
        }
    }

    private static boolean isSkillManifest(String entryName) {
        List<String> parts = Arrays.stream(entryName.replace('\\', '/').split("/"))
                .filter(part -> !part.isEmpty() && !".".equals(part)).toList();
        return (parts.size() == 1 || parts.size() == 2)
                && "skill.md".equals(parts.get(parts.size() - 1).toLowerCase(Locale.ROOT));
    }
}
