/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Checks the cursor token against the bytes Python 0.2.5 produces and accepts for the same values, so a
 * cursor issued by one side can be read by the other when both read the same history file.
 *
 * @since 2026-12-23
 */
class HistoryCursorTest {
    // STREAM is sha256("session-abc123" followed by the NUL byte).
    private static final String STREAM = "a1a91bd88951a3bb52cb9b4a4362fda6cbf80f62102548b8ef41a65bd27af971";

    @Test
    void encodesTheBytesPythonProduces() {
        assertThat(HistoryCursor.streamKey("session-abc123")).isEqualTo(STREAM);
        assertThat(new HistoryCursor(STREAM, 0, 1700000000000L, 1234, 567).encode()).isEqualTo(
                "eyJkZXYiOjAsImVuZCI6MTIzNCwiaW5vIjoxNzAwMDAwMDAwMDAwLCJwb3MiOjU2Nywic3RyZWFtIjoiYTFhOTFiZDg4"
                        + "OTUxYTNiYjUyY2I5YjRhNDM2MmZkYTZjYmY4MGY2MjEwMjU0OGI4ZWY0MWE2NWJkMjdhZjk3MSIsInYiOjF9");
        assertThat(new HistoryCursor(STREAM, 0, 1700000000000L, 50, 0).encode()).isEqualTo(
                "eyJkZXYiOjAsImVuZCI6NTAsImlubyI6MTcwMDAwMDAwMDAwMCwicG9zIjowLCJzdHJlYW0iOiJhMWE5MWJkODg5NTFhM2Ji"
                        + "NTJjYjliNGE0MzYyZmRhNmNiZjgwZjYyMTAyNTQ4YjhlZjQxYTY1YmQyN2FmOTcxIiwidiI6MX0");
    }

    @Test
    void readsATokenPythonProduces() {
        // base64url of {"dev":0,"end":900,"ino":1700000000000,"pos":900,"stream":"<STREAM>","v":1}
        String pythonToken = "eyJkZXYiOjAsImVuZCI6OTAwLCJpbm8iOjE3MDAwMDAwMDAwMDAsInBvcyI6OTAwLCJzdHJlYW0iOiJhMWE5MWJk"
                + "ODg5NTFhM2JiNTJjYjliNGE0MzYyZmRhNmNiZjgwZjYyMTAyNTQ4YjhlZjQxYTY1YmQyN2FmOTcxIiwidiI6MX0";

        HistoryCursor cursor = HistoryCursor.decode(pythonToken, STREAM);

        assertThat(cursor.device()).isZero();
        assertThat(cursor.inode()).isEqualTo(1700000000000L);
        assertThat(cursor.end()).isEqualTo(900);
        assertThat(cursor.position()).isEqualTo(900);
        assertThat(cursor.streamKey()).isEqualTo(STREAM);
    }

    @Test
    void acceptsPaddingPythonNeverSendsButOtherClientsMight() {
        String padded = "eyJkZXYiOjAsImVuZCI6OTAwLCJpbm8iOjE3MDAwMDAwMDAwMDAsInBvcyI6OTAwLCJzdHJlYW0iOiJhMWE5MWJk"
                + "ODg5NTFhM2JiNTJjYjliNGE0MzYyZmRhNmNiZjgwZjYyMTAyNTQ4YjhlZjQxYTY1YmQyN2FmOTcxIiwidiI6MX0=";

        assertThat(HistoryCursor.decode(padded, STREAM).end()).isEqualTo(900);
    }

    @Test
    void rejectsTokensThatCannotBeUsed() {
        String valid = new HistoryCursor(STREAM, 0, 1700000000000L, 1234, 567).encode();

        assertThatThrownBy(() -> HistoryCursor.decode(null, STREAM))
                .isInstanceOf(HistoryCursor.InvalidHistoryCursorException.class);
        assertThatThrownBy(() -> HistoryCursor.decode("   ", STREAM))
                .isInstanceOf(HistoryCursor.InvalidHistoryCursorException.class);
        assertThatThrownBy(() -> HistoryCursor.decode("not base64!!", STREAM))
                .isInstanceOf(HistoryCursor.InvalidHistoryCursorException.class);
        assertThatThrownBy(() -> HistoryCursor.decode("aGVsbG8", STREAM))
                .isInstanceOf(HistoryCursor.InvalidHistoryCursorException.class);
        assertThatThrownBy(() -> HistoryCursor.decode(valid, HistoryCursor.streamKey("session-other")))
                .isInstanceOf(HistoryCursor.InvalidHistoryCursorException.class)
                .hasMessageContaining("different session");
        // The same fields under a version this server does not speak.
        String futureVersion = new String(java.util.Base64.getUrlEncoder().withoutPadding().encode((
                "{\"dev\":0,\"end\":1234,\"ino\":1700000000000,\"pos\":567,\"stream\":\"" + STREAM
                        + "\",\"v\":2}").getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThatThrownBy(() -> HistoryCursor.decode(futureVersion, STREAM))
                .isInstanceOf(HistoryCursor.InvalidHistoryCursorException.class)
                .hasMessageContaining("version");
    }

    @Test
    void refusesOffsetsOutsideTheSnapshot() {
        assertThatThrownBy(() -> new HistoryCursor(STREAM, 0, 1, 100, 101))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HistoryCursor(STREAM, 0, 1, -1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HistoryCursor(" ", 0, 1, 10, 5))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
