/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.server.skill.FileTrees;
import com.openjiuwen.service.server.skill.SkillInstall;
import com.openjiuwen.service.server.skill.SkillStore;
import com.openjiuwen.service.server.skill.SkillVersions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The private copy of a skill an agent rewrites, and the way back.
 *
 * <p>The installed skill is not touched before the agent has finished. Python prepares and clears it first and lets the
 * agent work in it, so a failed run there loses the experience and can leave a half written skill.
 *
 * @since 2026-12-28
 */
final class RebuildWorkspace implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RebuildWorkspace.class);
    private static final String MAIN_FILE = "SKILL.md";
    private static final String ARCHIVE = ".archive";

    /** Rollback pairs of agent-core, not to be confused with the version archive. */
    private static final String PAIRS = "archive";
    private static final int MAX_PAIRS = 10;
    private static final DateTimeFormatter PAIR_VERSION = DateTimeFormatter.ofPattern("'v'yyyyMMdd'T'HHmmss")
            .withZone(ZoneOffset.UTC);
    private static final Pattern EXPERIENCE_INDEX = Pattern.compile(
            "<!-- evolution-index-start -->.*?<!-- evolution-index-end -->", Pattern.DOTALL);

    private final Path skill;
    private final String version;
    private final RebuildExperience experience;
    private final String skillState;
    private final String sourceState;
    private final Path root;
    private final Path draft;
    private byte[] original;
    private String draftState;

    private RebuildWorkspace(Path skill, String version, RebuildExperience experience, String skillState,
            String sourceState, Path root) {
        this.skill = skill;
        this.version = version;
        this.experience = experience;
        this.skillState = skillState;
        this.sourceState = sourceState;
        this.root = root;
        this.draft = root.resolve(skill.getFileName().toString());
    }

    /**
     * Copies a skill for the agent.
     *
     * @param skill directory of the skill
     * @param version archived version to rebuild, empty for a skill without versions
     * @param skillState checksum of the skill, taken before the experience was read
     * @param experience experience to work in
     * @return the copy
     * @throws IOException when a file cannot be copied
     */
    static RebuildWorkspace prepare(Path skill, String version, String skillState, RebuildExperience experience)
            throws IOException {
        Path source = sourceOf(skill, version);
        String sourceState = SkillVersions.checksum(source);
        // The real path, because the agent's file tools compare real paths and a temp directory can be a link.
        RebuildWorkspace workspace = new RebuildWorkspace(skill, version, experience, skillState, sourceState,
                Files.createTempDirectory("skill-rebuild-").toRealPath());
        try {
            workspace.fill(source);
        } catch (IOException error) {
            workspace.close();
            throw error;
        }
        return workspace;
    }

    private static Path sourceOf(Path skill, String version) {
        return version.isEmpty() ? skill : SkillVersions.of(skill).directoryOf(version);
    }

    private void fill(Path source) throws IOException {
        Files.createDirectory(draft);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(source)) {
            for (Path child : children) {
                if (!ARCHIVE.equals(child.getFileName().toString())) {
                    FileTrees.copy(child, draft.resolve(child.getFileName().toString()));
                }
            }
        }
        Path mainFile = draft.resolve(MAIN_FILE);
        original = Files.readAllBytes(mainFile);
        // What agent-core renders from the experience must not be worked into the skill a second time.
        FileTrees.delete(draft.resolve("evolution"));
        String text = new String(original, StandardCharsets.UTF_8);
        if (EXPERIENCE_INDEX.matcher(text).find()) {
            Files.writeString(mainFile, EXPERIENCE_INDEX.matcher(text).replaceAll("").stripTrailing() + "\n");
        }
        Files.deleteIfExists(draft.resolve(RebuildExperience.FILE_NAME));
        draftState = SkillVersions.checksum(draft);
        Files.write(draft.resolve(RebuildExperience.FILE_NAME), experience.content());
    }

    /**
     * Returns the copy that is handed to the agent.
     *
     * @return the directory the agent works in
     */
    Path draft() {
        return draft;
    }

    /**
     * Puts the rewritten skill in the place of the old one, without the experience that is part of it now. Both the old
     * text and the experience stay as a rollback pair in {@code archive/}.
     *
     * @param store the skills of the user
     * @param now time of the change
     * @throws IOException when a file cannot be copied; the installed skill is then unchanged
     * @throws com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException when the agent left no
     *     valid or no new skill, or when somebody else changed the installed one meanwhile
     */
    void install(SkillStore store, Instant now) throws IOException {
        // Copying refuses links, so nothing written below can leave the directory.
        Path rewritten = root.resolve("rewritten");
        FileTrees.copy(draft, rewritten);
        Files.deleteIfExists(rewritten.resolve(RebuildExperience.FILE_NAME));
        FileTrees.delete(rewritten.resolve(ARCHIVE));
        SkillPackages.readManifest(rewritten);
        if (experience.isUsable() && draftState.equals(SkillVersions.checksum(rewritten))) {
            throw RebuildJob.failure("Agent 未改写技能，经验已保留，请重试。");
        }
        keepPair(rewritten.resolve(PAIRS), now);
        Path content = version.isEmpty() ? rewritten : withVersion(rewritten, now);
        store.exclusively(() -> {
            if (!skillState.equals(SkillVersions.checksum(skill))
                    || !sourceState.equals(SkillVersions.checksum(sourceOf(skill, version)))) {
                throw RebuildJob.failure("技能在重建期间已被修改，本次结果未应用，请重试。");
            }
            return store.install(new SkillInstall(content, copy -> true, null, null, skill.getFileName().toString(),
                    true, RebuildJob.CODE_FAILED));
        });
    }

    /**
     * Only the default version is also the working copy; another one is replaced in the archive alone.
     *
     * @param rewritten directory with the checked result of the agent
     * @param now time of the change, stored in the version index
     * @return directory with the complete skill to install, its version archive included
     * @throws IOException when a file cannot be read, copied or deleted
     */
    private Path withVersion(Path rewritten, Instant now) throws IOException {
        Path result = root.resolve("result");
        if (SkillVersions.of(skill).current().filter(version::equals).isPresent()) {
            FileTrees.copy(rewritten, result);
            FileTrees.copy(skill.resolve(ARCHIVE), result.resolve(ARCHIVE));
        } else {
            FileTrees.copy(skill, result);
            Files.deleteIfExists(result.resolve(RebuildExperience.FILE_NAME));
        }
        SkillVersions versions = SkillVersions.of(result);
        Path copy = versions.directoryOf(version);
        FileTrees.delete(copy);
        FileTrees.copy(rewritten, copy);
        versions.touch(version, RebuildJob.timestamp(now));
        return result;
    }

    private void keepPair(Path pairs, Instant now) throws IOException {
        if (!Files.isDirectory(pairs, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(pairs);
        }
        String base = PAIR_VERSION.format(now);
        String name = base;
        for (int suffix = 2; Files.exists(textOf(pairs, name)) || Files.exists(experienceOf(pairs, name)); suffix++) {
            name = String.format(Locale.ROOT, "%s_%02d", base, suffix);
        }
        Files.write(textOf(pairs, name), original);
        Files.write(experienceOf(pairs, name), experience.content());

        List<String> complete = new ArrayList<>();
        try (DirectoryStream<Path> texts = Files.newDirectoryStream(pairs, "SKILL.v*.md")) {
            for (Path text : texts) {
                String file = text.getFileName().toString();
                String pair = file.substring("SKILL.".length(), file.length() - ".md".length());
                if (Files.isRegularFile(experienceOf(pairs, pair))) {
                    complete.add(pair);
                }
            }
        }
        complete.sort(Collections.reverseOrder());
        for (String old : complete.subList(Math.min(MAX_PAIRS, complete.size()), complete.size())) {
            Files.delete(textOf(pairs, old));
            Files.delete(experienceOf(pairs, old));
        }
    }

    private static Path textOf(Path pairs, String pair) {
        return pairs.resolve("SKILL." + pair + ".md");
    }

    private static Path experienceOf(Path pairs, String pair) {
        return pairs.resolve("evolutions." + pair + ".json");
    }

    @Override
    public void close() {
        try {
            FileTrees.delete(root);
        } catch (IOException error) {
            log.warn("A temporary directory of a rebuild remains, directory={}", root, error);
        }
    }
}
