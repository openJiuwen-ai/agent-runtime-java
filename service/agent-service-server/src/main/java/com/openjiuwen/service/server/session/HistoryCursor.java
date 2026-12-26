/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Opaque token that resumes a {@code history.get} stream where the previous batch stopped.
 *
 * <p>The wire format is the one Python 0.2.5 uses ({@code _encode_history_cursor}): a JSON object with
 * sorted keys, encoded as URL-safe base64 without padding. A cursor is only valid for the file it was issued
 * for, so the token names the stream, the file identity and the end of the snapshot the stream reads from.
 * A record appended after the first batch is therefore invisible to later batches, which keeps a restored
 * timeline free of duplicates.
 *
 * @param streamKey hash that names the session stream
 * @param device file store identity
 * @param inode file identity
 * @param end byte offset the snapshot ends at
 * @param position byte offset the next batch starts at, read backwards
 * @since 2026-12-23
 */
public record HistoryCursor(String streamKey, long device, long inode, long end, long position) {

    /** Version of the wire format; a token of any other version is rejected. */
    public static final int VERSION = 1;

    // Padding is accepted although Python never sends it, so a token from a standard base64 encoder works.
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]+=*");

    /**
     * Creates a cursor after checking its offsets are consistent.
     */
    public HistoryCursor {
        if (streamKey == null || streamKey.isBlank()) {
            throw new IllegalArgumentException("history cursor requires a stream key");
        }
        if (end < 0 || position < 0 || position > end) {
            throw new IllegalArgumentException("history cursor position is outside the snapshot");
        }
    }

    /**
     * Encodes the token in the Python wire format.
     *
     * @return URL-safe base64 without padding
     */
    public String encode() {
        // Keys in sorted order, separators without spaces: the same bytes json.dumps(sort_keys=True) produces
        // for these ASCII-only values.
        String json = "{\"dev\":" + device + ",\"end\":" + end + ",\"ino\":" + inode + ",\"pos\":" + position
                + ",\"stream\":\"" + streamKey + "\",\"v\":" + VERSION + "}";
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Decodes a token and checks it belongs to the stream and the file it is presented with.
     *
     * @param token encoded cursor
     * @param streamKey hash of the session stream the caller reads
     * @return the cursor
     * @throws InvalidHistoryCursorException when the token is malformed, of another version, or issued for
     *                                       another stream
     */
    public static HistoryCursor decode(String token, String streamKey) {
        if (token == null || token.isBlank()) {
            throw new InvalidHistoryCursorException("history cursor must be a non-empty string");
        }
        String trimmed = token.strip();
        if (!TOKEN.matcher(trimmed).matches()) {
            throw new InvalidHistoryCursorException("history cursor is malformed");
        }
        Map<String, Object> payload;
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(trimmed);
            payload = parse(new String(decoded, StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException | IllegalStateException malformed) {
            throw new InvalidHistoryCursorException("history cursor is malformed");
        }
        if (!(payload.get("v") instanceof Number version) || version.longValue() != VERSION) {
            throw new InvalidHistoryCursorException("history cursor version is unsupported");
        }
        if (!streamKey.equals(payload.get("stream"))) {
            throw new InvalidHistoryCursorException("history cursor belongs to a different session");
        }
        try {
            return new HistoryCursor(streamKey, whole(payload, "dev"), whole(payload, "ino"),
                    whole(payload, "end"), whole(payload, "pos"));
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new InvalidHistoryCursorException("history cursor fields are invalid");
        }
    }

    /**
     * Hashes the stream a cursor belongs to. Python hashes {@code session_id + NUL + subagent_id}; phase one
     * has no subagent streams, so the second part is always empty.
     *
     * @param sessionId session identifier
     * @return lowercase hex SHA-256 of the stream key
     */
    public static String streamKey(String sessionId) {
        return FileSessionStore.sha256Of(sessionId + "\0");
    }

    private static Map<String, Object> parse(String json) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (!json.startsWith("{") || !json.endsWith("}")) {
            throw new IllegalStateException("not an object");
        }
        for (String pair : json.substring(1, json.length() - 1).split(",")) {
            int colon = pair.indexOf(':');
            if (colon < 0) {
                throw new IllegalStateException("not a pair");
            }
            String key = pair.substring(0, colon).replace("\"", "").strip();
            String value = pair.substring(colon + 1).strip();
            fields.put(key, value.startsWith("\"") ? value.substring(1, value.length() - 1) : number(value));
        }
        return fields;
    }

    private static Object number(String value) {
        return value.contains(".") || value.contains("e") || value.contains("E")
                ? (Object) Double.parseDouble(value)
                : (Object) Long.parseLong(value);
    }

    private static long whole(Map<String, Object> payload, String key) {
        if (!(payload.get(key) instanceof Number number)) {
            throw new IllegalArgumentException(key + " is not a number");
        }
        return number.longValue();
    }

    /** Signals that a history cursor cannot be used. The code is the one the WebUI handles. */
    public static final class InvalidHistoryCursorException extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception with the message that says what is wrong with the cursor.
         *
         * @param message what is wrong with the cursor
         */
        public InvalidHistoryCursorException(String message) {
            super(message);
        }
    }
}
