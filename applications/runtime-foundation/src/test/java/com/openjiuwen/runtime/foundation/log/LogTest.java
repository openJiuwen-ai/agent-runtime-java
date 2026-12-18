/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

/**
 * Port of foundation/tests/unit_tests/test_log.py plus the masking helpers of foundation/log/utils.py.
 *
 * @since 2026-12-18
 */
class LogTest {
    @TempDir
    Path tmp;

    @AfterEach
    void tearDown() {
        Config.setEnvironment(null);
    }

    @Test
    void setupLogging_maxBytesConfig_rotatesWithoutErrors() throws Exception {
        // Given
        Path config = Path.of(LogTest.class.getResource("/config/max_bytes_logging.yaml").toURI());
        Path logFile = tmp.resolve("logs/deployment_service.log");
        Config.setEnvironment(name -> Map.of(Config.ENV_LOG_FILE, logFile.toString()).get(name));

        // When
        Optional<String> resolved = Config.setupLogging(config.toString(), null);
        Logger logger = Config.getLogger(LogTest.class.getName());
        for (int i = 0; i < 100; i++) {
            logger.debug("debug message");
            logger.info("info message");
            logger.error("error message");
        }

        // Then
        assertThat(resolved).contains(logFile.toString());
        assertThat(Files.exists(logFile)).isTrue();
    }

    @Test
    void setupLogging_fileDisabledMarker_returnsNoLogFile() throws Exception {
        // Given
        Path config = Path.of(LogTest.class.getResource("/config/max_bytes_logging.yaml").toURI());
        Config.setEnvironment(name -> Map.of(Config.ENV_LOG_FILE, "disabled").get(name));

        // When
        Optional<String> resolved = Config.setupLogging(config.toString(), null);

        // Then
        assertThat(resolved).isEmpty();
    }

    @Test
    void maskUserdata_longValue_keepsPrefixBytes() {
        // Given / When / Then
        assertThat(Utils.maskUserdata(null)).isEqualTo("None");
        assertThat(Utils.maskUserdata("short")).isEqualTo("short");
        assertThat(Utils.maskUserdata("0123456789abc")).isEqualTo("0123456789***");
        assertThat(Utils.maskUserdata("\u4e2d\u4e2d\u4e2d\u4e2d", 10)).isEqualTo("\u4e2d\u4e2d\u4e2d***");
        assertThat(Utils.maskCmd(List.of("run", "--userdata", "0123456789abc", "-v")))
                .isEqualTo("run --userdata 0123456789*** -v");
    }
}
