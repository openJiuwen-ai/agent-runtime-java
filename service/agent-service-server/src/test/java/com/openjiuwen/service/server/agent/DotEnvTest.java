/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/**
 * Covers the {@code .env} reader: the line formats the gateway writes, a missing file, and a change to the
 * file being visible without a restart.
 *
 * @since 2026-12-19
 */
class DotEnvTest {

    @TempDir
    Path directory;

    private Path envFile() {
        return directory.resolve(".env");
    }

    private void write(String content) throws IOException {
        java.nio.file.Files.writeString(envFile(), content, StandardCharsets.UTF_8);
    }

    @Test
    void readsPlainAssignments() throws IOException {
        write("API_KEY=sk-plain\nMODEL_NAME=model-x\n");

        DotEnv dotenv = new DotEnv(envFile());

        assertThat(dotenv.exists()).isTrue();
        assertThat(dotenv.get("API_KEY")).isEqualTo("sk-plain");
        assertThat(dotenv.get("MODEL_NAME")).isEqualTo("model-x");
    }

    @Test
    void skipsCommentsBlankLinesAndLinesWithoutAnAssignment() throws IOException {
        write("# a comment\n\n   \nNOT_AN_ASSIGNMENT\nAPI_KEY=sk-1\n");

        assertThat(new DotEnv(envFile()).values()).containsExactlyInAnyOrderEntriesOf(Map.of("API_KEY", "sk-1"));
    }

    @Test
    void stripsSingleAndDoubleQuotes() throws IOException {
        write("A=\"double quoted\"\nB='single quoted'\nC=\"unbalanced\n");

        DotEnv dotenv = new DotEnv(envFile());

        assertThat(dotenv.get("A")).isEqualTo("double quoted");
        assertThat(dotenv.get("B")).isEqualTo("single quoted");
        assertThat(dotenv.get("C")).isEqualTo("\"unbalanced");
    }

    @Test
    void acceptsExportPrefixAndSurroundingSpaces() throws IOException {
        write("export API_KEY = sk-exported\n  MODEL_NAME=model-x  \n");

        DotEnv dotenv = new DotEnv(envFile());

        assertThat(dotenv.get("API_KEY")).isEqualTo("sk-exported");
        assertThat(dotenv.get("MODEL_NAME")).isEqualTo("model-x");
    }

    @Test
    void keepsInlineHashBecauseGatewayValuesMayContainIt() throws IOException {
        write("API_KEY=sk-abc#def\n");

        assertThat(new DotEnv(envFile()).get("API_KEY")).isEqualTo("sk-abc#def");
    }

    @Test
    void aLaterDuplicateWins() throws IOException {
        write("API_KEY=old\nAPI_KEY=new\n");

        assertThat(new DotEnv(envFile()).get("API_KEY")).isEqualTo("new");
    }

    @Test
    void aMissingFileIsAnEmptyEnvironment() {
        DotEnv dotenv = new DotEnv(envFile());

        assertThat(dotenv.exists()).isFalse();
        assertThat(dotenv.values()).isEmpty();
        assertThat(dotenv.get("API_KEY")).isEmpty();
    }

    @Test
    void anUnknownKeyIsEmpty() throws IOException {
        write("API_KEY=sk-1\n");

        assertThat(new DotEnv(envFile()).get("NOPE")).isEmpty();
    }

    @Test
    void aChangeTakesEffectOnTheNextLookup() throws IOException {
        write("API_KEY=old\n");
        DotEnv dotenv = new DotEnv(envFile());
        assertThat(dotenv.get("API_KEY")).isEqualTo("old");

        write("API_KEY=new\n");

        assertThat(dotenv.get("API_KEY")).isEqualTo("new");
    }

    @Test
    void aSameSizeRewriteInTheSameMillisecondIsSeen() throws IOException {
        write("API_KEY=aaaa\n");
        DotEnv dotenv = new DotEnv(envFile());
        Path file = envFile();
        java.nio.file.Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));

        write("API_KEY=bbbb\n");
        java.nio.file.Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));

        assertThat(dotenv.get("API_KEY")).isEqualTo("bbbb");
    }

    @Test
    void valuesAreCopiedSoLaterLookupsCannotBeAffected() throws IOException {
        write("API_KEY=sk-1\n");

        Map<String, String> first = new DotEnv(envFile()).values();

        assertThatThrownByMutating(first);
    }

    private static void assertThatThrownByMutating(Map<String, String> values) {
        try {
            values.put("API_KEY", "changed");
            throw new AssertionError("the returned map must be immutable");
        } catch (UnsupportedOperationException expected) {
            // immutable, as required
        }
    }
}
