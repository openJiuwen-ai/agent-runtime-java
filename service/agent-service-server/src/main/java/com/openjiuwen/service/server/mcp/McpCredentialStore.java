/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypted tokens of the MCP servers of one user, one file per server.
 *
 * <p>The files belong to the Java kernel (decision MC-5). The Python kernel derives its key from identifiers of the
 * machine and keeps its files in {@code credentials/}; this class neither reads nor changes them.
 *
 * <p>Encryption is AES-256-GCM (NIST SP 800-38D, 2007, https://csrc.nist.gov/pubs/sp/800/38/d/final; standard,
 * unverified) with a random key next to the files. It protects a file that is copied alone, for example into a bug
 * report, not against a process of the same user. The server name is authenticated with the content, so a file renamed
 * to another server does not hand its tokens to that server.
 *
 * <p>Reading never fails: tokens that cannot be read are the same as no tokens, and the user is asked for them again.
 *
 * @since 2026-12-23
 */
final class McpCredentialStore {

    private static final Logger log = LoggerFactory.getLogger(McpCredentialStore.class);

    private static final String DIRECTORY = "credentials-java";
    private static final String KEY_FILE = "master.key";
    private static final String VERSION = "java-1";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, String>> TEXT_MAP = new TypeReference<>() {
    };

    private final Path mcpDirectory;
    private final Path directory;

    /**
     * Opens the credentials of one user. Nothing is read or created yet.
     *
     * @param mcpDirectory MCP directory of the user
     */
    McpCredentialStore(Path mcpDirectory) {
        this.mcpDirectory = mcpDirectory.toAbsolutePath().normalize();
        this.directory = this.mcpDirectory.resolve(DIRECTORY);
    }

    /**
     * Reads the tokens of a server.
     *
     * @param server server name
     * @return variable name to value, empty when there are none or they cannot be read
     */
    Map<String, String> load(String server) {
        try {
            Map<String, String> envelope = MAPPER.readValue(Files.readAllBytes(fileOf(server)), TEXT_MAP);
            Optional<byte[]> key = readKey();
            if (envelope == null || !VERSION.equals(envelope.get("v")) || key.isEmpty()) {
                return unreadable(server, "foreign file or missing key");
            }
            byte[] plain = crypt(Cipher.DECRYPT_MODE, key.get(), decode(envelope.get("nonce")), server,
                    decode(envelope.get("ct")));
            return MAPPER.readValue(plain, TEXT_MAP);
        } catch (NoSuchFileException e) {
            return Map.of();
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            return unreadable(server, e.getClass().getSimpleName());
        }
    }

    /**
     * Adds tokens to those of a server and replaces the ones of the same name.
     *
     * @param server server name
     * @param tokens variable name to value
     * @throws McpStorageException when they cannot be stored
     */
    void save(String server, Map<String, String> tokens) {
        ReentrantLock lock = McpFiles.lockOf(mcpDirectory);
        lock.lock();
        try {
            Map<String, String> merged = new LinkedHashMap<>(load(server));
            merged.putAll(tokens);
            McpFiles.createPrivateDirectory(directory);
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, readOrCreateKey(), nonce, server,
                    MAPPER.writeValueAsBytes(merged));
            Map<String, String> envelope = new LinkedHashMap<>();
            envelope.put("v", VERSION);
            envelope.put("nonce", Base64.getEncoder().encodeToString(nonce));
            envelope.put("ct", Base64.getEncoder().encodeToString(encrypted));
            McpFiles.replace(fileOf(server), MAPPER.writeValueAsBytes(envelope));
        } catch (JsonProcessingException e) {
            // Not passed on as the cause: its message can quote a token.
            throw new McpStorageException("Cannot encode the MCP credentials", null);
        } catch (IOException | GeneralSecurityException e) {
            throw new McpStorageException("Cannot store the MCP credentials", e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Deletes the tokens of a server.
     *
     * @param server server name
     * @throws McpStorageException when they still exist afterwards
     */
    void delete(String server) {
        ReentrantLock lock = McpFiles.lockOf(mcpDirectory);
        lock.lock();
        try {
            Files.deleteIfExists(fileOf(server));
        } catch (IOException e) {
            throw new McpStorageException("Cannot delete the MCP credentials", e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the file of a server. The digest keeps names apart that a file system would treat as equal, for example
     * names that differ only in case.
     *
     * @param server server name
     * @return the file, existing or not
     */
    Path fileOf(String server) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(server.getBytes(StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(digest) + ".json");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private Optional<byte[]> readKey() throws IOException {
        try {
            byte[] key = Files.readAllBytes(directory.resolve(KEY_FILE));
            return key.length == KEY_BYTES ? Optional.of(key) : Optional.empty();
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    /**
     * The key is never replaced: processes that share the directory would lose the tokens written with the old one. All
     * of them read the file back, so they agree on the key whichever process created it.
     *
     * @return the key the tokens are encrypted with
     * @throws IOException when the key file cannot be read or created
     */
    private byte[] readOrCreateKey() throws IOException {
        if (readKey().isEmpty()) {
            byte[] key = new byte[KEY_BYTES];
            RANDOM.nextBytes(key);
            McpFiles.createIfAbsent(directory.resolve(KEY_FILE), key);
        }
        return readKey().orElseThrow(() -> new McpStorageException(
                "The key of the MCP credentials is damaged; delete " + DIRECTORY + "/" + KEY_FILE
                        + " and enter the tokens again", null));
    }

    private static byte[] crypt(int mode, byte[] key, byte[] nonce, String server, byte[] input)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(server.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(input);
    }

    private static byte[] decode(String value) {
        return Base64.getDecoder().decode(value == null ? "" : value);
    }

    /**
     * The reason names a kind only: a parser message could quote a token, a file message holds the tenant key.
     *
     * @param server the name of the server whose credentials are unreadable
     * @param reason the kind of reason why they are unreadable
     * @return the record of the server that marks its credentials as unreadable
     */
    private static Map<String, String> unreadable(String server, String reason) {
        log.warn("MCP credentials cannot be read, treated as absent, server={} reason={}", server, reason);
        return Map.of();
    }
}
