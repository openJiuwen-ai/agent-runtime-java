/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Covers which records of {@code evolutions.json} reach the agent, and when a skill counts as having experience.
 *
 * @since 2026-12-28
 */
class RebuildExperienceTest {

    @TempDir
    Path skill;

    @Test
    void existsIn_variousFiles_onlyEntriesCount() throws IOException {
        assertThat(RebuildExperience.existsIn(skill)).isFalse();
        for (String content : List.of("", "no json", "[]", "{}", "{\"entries\": {}}", "{\"entries\": []}")) {
            write(content);
            assertThat(RebuildExperience.existsIn(skill)).as(content).isFalse();
        }
        write("{\"entries\": [{}]}");
        assertThat(RebuildExperience.existsIn(skill)).isTrue();
    }

    @Test
    void describe_mixedRecords_bestFirstWithoutWeakAndSkipped() throws IOException {
        write("{\"entries\": [" + String.join(",", record("old", 0.7, "2026-01-01", "first", ""),
                record("weak", 0.4, "2026-01-02", "weak text", ""), record("new", 0.7, "2026-01-03", "second", ""),
                record("skipped", 0.9, "2026-01-04", "skipped text", "duplicate"),
                "{\"id\": \"plain\", \"change\": {\"content\": \"default score\"}}", "\"no record\"") + "]}");

        RebuildExperience experience = RebuildExperience.read(skill);

        assertThat(experience.isUsable()).isTrue();
        assertThat(experience.describe()).isEqualTo("""
                Deterministic Rebuild Context:

                [new] About new
                target=body section=Instructions score=0.7
                second

                [old] About old
                target=body section=Instructions score=0.7
                first

                [plain]\s
                target=body section=Troubleshooting score=0.6
                default score""");
    }

    @Test
    void describe_moreThanTheLimits_restIsOnlyNamed() throws IOException {
        write("{\"entries\": [" + IntStream.range(0, 42).mapToObj(index ->
                record("r" + index, 0.9, String.format("2026-01-01T%04d", 1000 - index), "text", ""))
                .collect(Collectors.joining(",")) + "]}");
        assertThat(RebuildExperience.read(skill).describe()).contains("[r39] ").doesNotContain("[r40] ").endsWith("""

                Overflow Summary Index:
                - r40 | About r40 | target=body | section=Instructions | score=0.9 | updated_at=2026-01-01T0960
                - r41 | About r41 | target=body | section=Instructions | score=0.9 | updated_at=2026-01-01T0959
                Read overflow details only if they are needed for the rebuild.""");

        String emoji = "\uD83D\uDE00";
        write("{\"entries\": [" + record("long", 0.9, "", emoji.repeat(20_001), "") + ","
                + record("next", 0.8, "", "unread", "") + "]}");
        assertThat(RebuildExperience.read(skill).describe()).contains("\n" + emoji.repeat(20_000) + "\n\nOverflow")
                .contains("- next | ").doesNotContain("unread");
    }

    private void write(String content) throws IOException {
        Files.writeString(skill.resolve("evolutions.json"), content);
    }

    private static String record(String id, double score, String timestamp, String content, String skipReason) {
        return "{\"id\": \"" + id + "\", \"summary\": \"About " + id + "\", \"score\": " + score
                + ", \"timestamp\": \"" + timestamp + "\", \"change\": {\"section\": \"Instructions\", \"target\": "
                + "\"body\", \"content\": \"" + content + "\", \"skip_reason\": \"" + skipReason + "\"}}";
    }
}
