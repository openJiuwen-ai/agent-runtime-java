/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.Collections;
import java.util.stream.Stream;

/**
 * Covers the extraction of the shipped skills and what their readers rely on.
 *
 * @since 2026-12-23
 */
class BuiltinSkillsTest {

    @TempDir
    Path home;

    @Test
    void extractTo_missingDirectory_writesBothFiles() throws IOException {
        Path directory = home.resolve("agent/skills-java");

        BuiltinSkills.extractTo(directory);

        assertThat(files(directory)).containsExactly("workswarm-builtin/SKILL.md",
                "workswarm-builtin/skill_display.md");
        SkillDocument skill = SkillDocument.read(directory.resolve("workswarm-builtin"));
        assertThat(SkillPackages.readManifest(skill.directory()).name()).isEqualTo("workswarm-builtin");
        assertThat(skill.agentName()).isEqualTo("workswarm-builtin");
        assertThat(skill.display()).containsOnlyKeys("display_name_zh", "description_zh", "display_name_en",
                "description_en");
    }

    @Test
    void skillDescription_isOneLineBothParsersReadAlike() throws IOException {
        BuiltinSkills.extractTo(home);

        List<String> lines = Files.readAllLines(home.resolve("workswarm-builtin/SKILL.md"));

        assertThat(lines.get(2)).startsWith("description: ").hasSizeGreaterThan(80);
        // A second colon would be invalid YAML; agent-core's line parser would not notice.
        assertThat(lines.get(2).substring("description: ".length())).doesNotContain(": ", "\"", " #");
        assertThat(lines.get(3)).isEqualTo("---");
    }

    @Test
    void extractTo_olderCopy_isReplaced() throws IOException {
        Path file = SkillFixture.file(home.resolve("workswarm-builtin/SKILL.md"), "old");

        BuiltinSkills.extractTo(home);

        assertThat(file).content().contains("package_skill", "send_file_to_user", "skill-drafts/");
    }

    @Test
    void extractTo_twoServersAtOnce_leavesCompleteFilesOnly() throws Exception {
        Callable<Void> start = () -> {
            BuiltinSkills.extractTo(home);
            return null;
        };
        ExecutorService pool = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(8));
        try {
            for (Future<Void> future : pool.invokeAll(Collections.nCopies(8, start))) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(files(home)).containsExactly("workswarm-builtin/SKILL.md",
                "workswarm-builtin/skill_display.md");
    }

    private static List<String> files(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/')).sorted().toList();
        }
    }
}
