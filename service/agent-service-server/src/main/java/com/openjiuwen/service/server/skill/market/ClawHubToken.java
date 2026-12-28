/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.server.skill.SkillStore;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * The ClawHub token of one user, at {@code clawhub.token} of {@code skills_state.json}.
 *
 * <p>The Python kernel keeps it there as plain text and both kernels share the file, so it cannot be encrypted. The
 * file is readable for its owner only. Neither the token nor the text of a parser failure, which quotes the file, may
 * reach a log or an answer.
 *
 * @since 2026-12-28
 */
final class ClawHubToken {

    /** The ledger of the skills, which holds the token. */
    static final String LEDGER = "skills_state.json";

    private static final Logger log = LoggerFactory.getLogger(ClawHubToken.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HUB = "clawhub";
    private static final String TOKEN = "token";
    private static final int SHOWN_CHARACTERS = 4;

    private ClawHubToken() {
    }

    /**
     * Reads the token. A damaged ledger counts as one without a token, as it does for the list of skills.
     *
     * @param skillsDirectory directory of the managed skills
     * @return the token, empty when there is none
     */
    static String read(Path skillsDirectory) {
        try {
            return readLedger(skillsDirectory).path(HUB).path(TOKEN).asText("").strip();
        } catch (IOException error) {
            log.warn("The ClawHub token cannot be read, error={}", error.getClass().getSimpleName());
            return "";
        }
    }

    /**
     * Stores the token; everything else in the ledger stays. An import writes the same file, so both take the lock of
     * the store.
     *
     * @param store the skills of the user
     * @param skillsDirectory directory of the managed skills
     * @param token the token, empty to forget it
     * @throws IOException when the ledger is damaged or cannot be written; it is unchanged then
     */
    static void write(SkillStore store, Path skillsDirectory, String token) throws IOException {
        store.exclusively(() -> {
            ObjectNode ledger = readLedger(skillsDirectory);
            ObjectNode hub = ledger.get(HUB) instanceof ObjectNode existing ? existing : ledger.putObject(HUB);
            hub.put(TOKEN, token);
            // A temporary file is created with access for its owner only.
            Path temporary = Files.createTempFile(skillsDirectory, "." + LEDGER + ".", ".tmp");
            try {
                Files.write(temporary, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(ledger));
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    // The ledger also holds the records of all skills; a crash must not leave an empty one.
                    channel.force(true);
                }
                Files.move(temporary, skillsDirectory.resolve(LEDGER), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return token;
        });
    }

    /**
     * Returns the form of the token that may be shown: at most four characters at each end.
     *
     * @param token the token
     * @return the masked token of the same length in characters
     */
    static String mask(String token) {
        int length = token.codePointCount(0, token.length());
        if (length <= 2 * SHOWN_CHARACTERS) {
            return "*".repeat(length);
        }
        return token.substring(0, token.offsetByCodePoints(0, SHOWN_CHARACTERS))
                + "*".repeat(length - 2 * SHOWN_CHARACTERS)
                + token.substring(token.offsetByCodePoints(token.length(), -SHOWN_CHARACTERS));
    }

    private static ObjectNode readLedger(Path skillsDirectory) throws IOException {
        Path file = skillsDirectory.resolve(LEDGER);
        if (!Files.exists(file)) {
            ObjectNode empty = MAPPER.createObjectNode();
            for (String list : List.of("marketplaces", "installed_plugins", "local_skills")) {
                empty.set(list, MAPPER.createArrayNode());
            }
            return empty;
        }
        JsonNode content;
        try {
            content = MAPPER.readTree(Files.readAllBytes(file));
        } catch (JacksonException ignored) {
            // The cause is dropped on purpose: its message quotes the document.
            throw new IOException("The skill ledger is not JSON");
        }
        if (content instanceof ObjectNode ledger) {
            return ledger;
        }
        throw new IOException("The skill ledger is not a JSON object");
    }
}
