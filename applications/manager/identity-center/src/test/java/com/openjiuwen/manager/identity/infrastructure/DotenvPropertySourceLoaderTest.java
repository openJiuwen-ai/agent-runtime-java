/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Tests for {@link DotenvPropertySourceLoader}: the management-plane {@code .env} file is read with the
 * python-dotenv rules that pydantic-settings applies in identity_center/infrastructure/config.py.
 *
 * @since 2026-12-18
 */
class DotenvPropertySourceLoaderTest {
    @TempDir
    Path tmp;

    @Test
    void parse_quotedValues_stripQuotesAndDecodeEscapes() {
        // Given
        String content = String.join("\n",
                "A=\"\"",
                "B=\"user\"",
                "C='single \\' quote \\n raw'",
                "D=\"tab\\there \\\"q\\\" \\\\ end\"",
                "E=\"multi",
                "line\"",
                "");

        // When
        Map<String, String> values = DotenvPropertySourceLoader.parse(content, Map.of());

        // Then
        assertThat(values).containsEntry("A", "")
                .containsEntry("B", "user")
                .containsEntry("C", "single ' quote \\n raw")
                .containsEntry("D", "tab\there \"q\" \\ end")
                .containsEntry("E", "multi\nline");
    }

    @Test
    void parse_unquotedValues_cutInlineCommentsAndExport() {
        // Given
        String content = String.join("\n",
                "# full-line comment",
                "export EXPORTED=yes",
                "PLAIN=value with spaces   ",
                "COMMENTED=value # comment",
                "HASH=a#b",
                "EMPTY_COMMENT= # only a comment",
                "NOVALUE=#novalue",
                "BARE_KEY",
                "EMPTY=",
                "  SPACED = v ",
                "'QUOTED_KEY'=q",
                "QUOTED_THEN_COMMENT=\"x\"  # trailing");

        // When
        Map<String, String> values = DotenvPropertySourceLoader.parse(content, Map.of());

        // Then
        assertThat(values).containsEntry("EXPORTED", "yes")
                .containsEntry("PLAIN", "value with spaces")
                .containsEntry("COMMENTED", "value")
                .containsEntry("HASH", "a#b")
                .containsEntry("EMPTY_COMMENT", "")
                .containsEntry("NOVALUE", "#novalue")
                .containsEntry("BARE_KEY", null)
                .containsEntry("EMPTY", "")
                .containsEntry("SPACED", "v")
                .containsEntry("QUOTED_KEY", "q")
                .containsEntry("QUOTED_THEN_COMMENT", "x");
    }

    @Test
    void parse_invalidStatement_isSkippedAndParsingContinues() {
        // Given: an unterminated quote makes the statement invalid
        String content = "BROKEN=\"never closed\nOK=1\n";

        // When
        Map<String, String> values = DotenvPropertySourceLoader.parse(content, Map.of());

        // Then: python-dotenv drops the statement and resumes on the next line
        assertThat(values).doesNotContainKey("BROKEN").containsEntry("OK", "1");
    }

    @Test
    void parse_posixVariables_resolveFileValuesBeforeEnvironment() {
        // Given
        String content = String.join("\n",
                "HOST=file-host",
                "URL=http://${HOST}:${PORT:-8765}/x",
                "FROM_ENV=${ONLY_ENV}",
                "MISSING=[${NOPE}]",
                "SINGLE='${HOST}'",
                "NOT_POSIX=${a:b}");

        // When
        Map<String, String> values = DotenvPropertySourceLoader.parse(content,
                Map.of("HOST", "env-host", "ONLY_ENV", "e"));

        // Then: override=True, so the file value wins over the process environment
        assertThat(values).containsEntry("URL", "http://file-host:8765/x")
                .containsEntry("FROM_ENV", "e")
                .containsEntry("MISSING", "[]")
                .containsEntry("SINGLE", "file-host")
                .containsEntry("NOT_POSIX", "${a:b}");
    }

    @Test
    void settings_managerEnvExampleThroughSpringImport_keepsFederationDisabled() throws IOException {
        // Given: the federation section of applications/manager/.env.example (values written as "" and "user"),
        // plus values that the Java .properties syntax would read differently
        String example;
        try (InputStream in = getClass().getResourceAsStream("/federation/manager-env-example.env")) {
            assertThat(in).isNotNull();
            example = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Path envFile = tmp.resolve(".env");
        Files.writeString(envFile, example + "\nIDENTITY_ADMIN_PASSWORD='admin-custom&\"password'\n"
                + "IDENTITY_USER1_PASSWORD=\"user1-custom: # password\"\n"
                + "identity_jwt_issuer=lower-case-key # comment\n"
                + "IDENTITY_SQLITE_PATH=C:\\data\\identity.db\n"
                + "IDENTITY_DB_PASSWORD='p${x'\n"
                + "IDENTITY_DB_USER=${a:b}-${c}\n", StandardCharsets.UTF_8);

        // When: the file is imported the way application.yml does it
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Empty.class)
                .web(WebApplicationType.NONE)
                .run("--spring.config.import=optional:file:" + envFile + "[.dotenv]")) {
            ConfigurableEnvironment env = ctx.getEnvironment();
            Settings settings = new Settings(env);

            // Then
            assertThat(settings.ssoServerUrl()).isEmpty();
            assertThat(settings.federationOidcSurface()).isEqualTo("user");
            assertThat(settings.federationOidcEnabled()).isFalse();
            assertThat(settings.federationDemoEnabled()).isFalse();
            assertThat(settings.adminPassword()).isEqualTo("admin-custom&\"password");
            assertThat(settings.user1Password()).isEqualTo("user1-custom: # password");
            assertThat(settings.jwtIssuer()).isEqualTo("lower-case-key");
            assertThat(settings.sqlitePath()).isEqualTo("C:\\data\\identity.db");
            assertThat(settings.dbPassword()).isEqualTo("p${x");
            assertThat(settings.dbUser()).isEqualTo("${a:b}-");
        }
    }

    /** Empty configuration for the import test. */
    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }
}
