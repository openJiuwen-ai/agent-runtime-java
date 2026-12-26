/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.file;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signed tokens for files the agent delivers to the user.
 *
 * <p>The format and the place of the secret are those of the Python product's {@code file_download_token.py}, because
 * the file server that validates the tokens belongs to the Python WebUI.
 *
 * <p>A token is {@code base64url(payload) + "." + hex(HMAC-SHA256(secret, base64url text))}. The payload is compact
 * JSON whose bytes must equal those Python writes: the WebUI recognises a file it has already saved by the token text.
 *
 * @since 2026-12-23
 */
public final class FileDownloadTokens {

    private static final Logger log = LoggerFactory.getLogger(FileDownloadTokens.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String PATH = "path";

    private static final String SESSION = "sid";

    private static final String DIGEST = "digest";

    private static final String EXPIRY = "exp";

    private static final String HTTP_BASE = "download_http_base";

    private static final String HTTP_BASE_ENVIRONMENT = "JIUWENSWARM_AGENT_DOWNLOAD_HTTP_BASE";

    private static final String LEGACY_HTTP_BASE_ENVIRONMENT = "JIUWENSWARM_AGENT_HTTP_BASE";

    private static final int BUFFER_BYTES = 64 * 1024;

    private final FileDownloadSecret secret;

    private final Function<String, String> environment;

    /**
     * Creates the token service.
     *
     * @param configDirectory directory of the shared secret file, used when the environment names no other
     * @param environment environment lookup
     */
    public FileDownloadTokens(Path configDirectory, Function<String, String> environment) {
        this.secret = new FileDownloadSecret(configDirectory, environment);
        this.environment = environment;
    }

    /**
     * Issues a token for a file. The token does not expire, and a changed file gets another token.
     *
     * <p>The caller checked the file by its real path. When a link stands in that path now, the agent replaced the file
     * or a directory after the check, and the token would hand out a file the check never saw.
     *
     * @param file the delivered file, as a real path
     * @param sessionId session the file was delivered to
     * @return the token, empty when the file cannot be read or no usable secret exists
     */
    public Optional<String> issue(Path file, String sessionId) {
        if (file == null || sessionId == null || sessionId.isBlank() || !isRealFile(file)) {
            return Optional.empty();
        }
        Optional<String> key = secret.findOrCreate();
        if (key.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put(PATH, file.toAbsolutePath().toString());
        payload.put(SESSION, sessionId);
        try {
            payload.put(DIGEST, digest(file));
        } catch (IOException unreadable) {
            log.warn("A delivered file cannot be read, session_id={}", sessionId, unreadable);
            return Optional.empty();
        }
        String httpBase = httpBase();
        if (!httpBase.isEmpty()) {
            payload.put(HTTP_BASE, httpBase);
        }
        return Optional.of(encode(payload, key.get()));
    }

    /**
     * Writes a signed token.
     *
     * @param payload the fields in the order Python writes them
     * @param key the secret
     * @return the token
     */
    static String encode(Map<String, String> payload, String key) {
        String encoded = Base64.getUrlEncoder().encodeToString(json(payload).getBytes(StandardCharsets.UTF_8));
        return encoded + "." + sign(encoded, key);
    }

    /**
     * Resolves a token to the file it was issued for.
     *
     * <p>The file itself must not be a link. Its directory may be reached through one, such as a linked data directory,
     * because Python signs the path as the agent wrote it; the digest binds the content all the same. A token of the
     * Python product without a digest is accepted as Python accepts it, but only for a path free of links. Tokens for
     * registered assets, whose registry only Python can read, are refused.
     *
     * <p>The agent can change the file at any time. Use a private copy and confirm it with {@link #isContentOf}.
     *
     * @param token the token
     * @param sessionId session of the request
     * @return the file, empty when the token is invalid, was issued to another session or the file is gone or changed
     */
    public Optional<Path> resolve(String token, String sessionId) {
        if (token == null || sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Optional<JsonNode> verified = secret.find().flatMap(key -> verifiedPayload(token, key));
        if (verified.isEmpty()) {
            log.debug("Download token refused: signature or format, session_id={}", sessionId);
            return Optional.empty();
        }
        JsonNode payload = verified.get();
        if (payload.hasNonNull("kind") || !isCurrent(payload)
                || !payload.path(SESSION).asText().strip().equals(sessionId.strip())) {
            log.debug("Download token refused: kind, expiry or session, session_id={}", sessionId);
            return Optional.empty();
        }
        return unchangedFile(payload);
    }

    /**
     * Tells whether a private copy holds the content a token was issued for.
     *
     * @param token the token
     * @param copy the copy of the resolved file
     * @return {@code true} when the copy has the signed digest, or when the token of the Python product has none
     */
    public boolean isContentOf(String token, Path copy) {
        try {
            Optional<JsonNode> payload = secret.find().flatMap(key -> verifiedPayload(token, key));
            return payload.isPresent() && hasSignedContent(payload.get(), copy);
        } catch (IOException unreadable) {
            log.warn("The copy of a delivered file cannot be read", unreadable);
            return false;
        }
    }

    /**
     * Reads the payload of a token after its signature was checked.
     *
     * @param token the token
     * @param key the secret
     * @return the payload, empty when the signature or the format is wrong
     */
    static Optional<JsonNode> verifiedPayload(String token, String key) {
        int separator = token.indexOf('.');
        if (separator < 0 || separator != token.lastIndexOf('.')) {
            return Optional.empty();
        }
        String encoded = token.substring(0, separator);
        byte[] signature = token.substring(separator + 1).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(sign(encoded, key).getBytes(StandardCharsets.UTF_8), signature)) {
            return Optional.empty();
        }
        try {
            String text = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            return Optional.ofNullable(JSON.readTree(text)).filter(JsonNode::isObject);
        } catch (IllegalArgumentException | JsonProcessingException malformed) {
            // The exception is not logged, its message can quote the payload.
            return Optional.empty();
        }
    }

    /**
     * Only the shape of a delivered file may omit the expiry; every other token must carry one.
     *
     * @param payload the payload of the token
     * @return whether the token is current
     */
    private static boolean isCurrent(JsonNode payload) {
        if (payload.has(EXPIRY)) {
            JsonNode expiry = payload.get(EXPIRY);
            return expiry.isNumber() && expiry.longValue() >= Instant.now().getEpochSecond();
        }
        Set<String> names = new HashSet<>();
        payload.fieldNames().forEachRemaining(names::add);
        if (!names.stream().allMatch(name -> payload.get(name).isTextual() && !payload.get(name).asText().isEmpty())) {
            return false;
        }
        names.remove(DIGEST);
        names.remove(HTTP_BASE);
        return names.equals(Set.of(PATH, SESSION));
    }

    private static Optional<Path> unchangedFile(JsonNode payload) {
        try {
            Path file = Path.of(payload.path(PATH).asText());
            boolean isAcceptable = payload.has(DIGEST) ? Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    : isRealFile(file);
            return file.isAbsolute() && isAcceptable && hasSignedContent(payload, file) ? Optional.of(file)
                    : Optional.empty();
        } catch (InvalidPathException | IOException unreadable) {
            log.debug("The file of a download token cannot be read", unreadable);
            return Optional.empty();
        }
    }

    private static boolean hasSignedContent(JsonNode payload, Path file) throws IOException {
        return !payload.has(DIGEST) || digest(file).equals(payload.get(DIGEST).asText());
    }

    private static boolean isRealFile(Path file) {
        try {
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    && file.toRealPath().equals(file.toAbsolutePath());
        } catch (IOException gone) {
            log.debug("A file disappeared while it was checked", gone);
            return false;
        }
    }

    /**
     * The address of a file bridge, which a deployment sets when the WebUI cannot read the agent's files itself.
     *
     * @return the address of a file bridge, empty when the WebUI reads the agent's files itself
     */
    private String httpBase() {
        String value = environment.apply(HTTP_BASE_ENVIRONMENT);
        if (value == null || value.isEmpty()) {
            value = environment.apply(LEGACY_HTTP_BASE_ENVIRONMENT);
        }
        String base = value == null ? "" : value.strip();
        int end = base.length();
        while (end > 0 && base.charAt(end - 1) == '/') {
            end--;
        }
        return base.substring(0, end);
    }

    private static String digest(Path file) throws IOException {
        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException("SHA-256 is not available", missing);
        }
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[BUFFER_BYTES];
            int count = input.read(buffer);
            while (count >= 0) {
                sha256.update(buffer, 0, count);
                count = input.read(buffer);
            }
        }
        return HexFormat.of().formatHex(sha256.digest());
    }

    private static String sign(String encoded, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException("HmacSHA256 is not available", missing);
        }
    }

    private static String json(Map<String, String> payload) {
        return payload.entrySet().stream().map(entry -> quote(entry.getKey()) + ":" + quote(entry.getValue()))
                .collect(Collectors.joining(",", "{", "}"));
    }

    /**
     * Quotes as Python's {@code json.dumps}. Jackson differs: it writes the hex digits of an escape in upper case.
     *
     * @param value the value to quote
     * @return the quoted value, as Python's {@code json.dumps} writes it
     */
    private static String quote(String value) {
        StringBuilder quoted = new StringBuilder(value.length() + 2).append('"');
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            switch (current) {
                case '"' -> quoted.append("\\\"");
                case '\\' -> quoted.append("\\\\");
                case '\n' -> quoted.append("\\n");
                case '\r' -> quoted.append("\\r");
                case '\t' -> quoted.append("\\t");
                case '\f' -> quoted.append("\\f");
                case '\b' -> quoted.append("\\b");
                default -> {
                    if (current < ' ') {
                        quoted.append("\\u").append(HexFormat.of().toHexDigits(current));
                    } else {
                        quoted.append(current);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }
}
