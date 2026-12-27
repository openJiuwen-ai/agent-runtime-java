/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Rewrites {@code models.defaults} in the gateway's {@code config.yaml} while leaving every other line of the
 * file byte for byte as it was.
 *
 * <p>The default file has hundreds of lines of comments, dozens of them inside {@code models.defaults} itself.
 * Serialising the file through a YAML library would lose them, or with snakeyaml 2.2 fail outright: the default
 * file carries 177 trailing comments and its serializer rejects them. So this class uses snakeyaml only to
 * find out where things are. It composes the file into nodes, reads the line and column marks, and then edits
 * the original text line by line. Lines it does not touch are copied verbatim, comments included.
 *
 * <p>When the file uses a construct that makes an in-place edit ambiguous the writer refuses and throws
 * {@link ConfigWriteException}; the file is not modified. See the design for the list of cases.
 *
 * @since 2026-12-21
 */
public final class ConfigFileWriter {

    /** Marker for "this field is not part of the edit": whatever is in the file stays. */
    public static final Object UNCHANGED = new Object() {
        @Override
        public String toString() {
            return "UNCHANGED";
        }
    };

    private ConfigFileWriter() {
    }

    /**
     * One model entry after the merge, in submitted order.
     *
     * @param originIndex index into the existing {@code models.defaults}, or null for a new entry
     * @param client fields of {@code model_client_config}: a value to write, {@code null} to remove the field,
     *             or {@link #UNCHANGED} to leave the file as it is
     * @param request fields of {@code model_config_obj}, same conventions
     * @param isDefault the {@code is_default} flag to write, or {@link #UNCHANGED}
     * @param alias the {@code alias} to write, {@code null} to remove it, or {@link #UNCHANGED}
     * @param modelId the {@code model_id} to write, {@code null} to remove it, or {@link #UNCHANGED}; written
     *             before {@code model_client_config} in a new entry
     */
    public record Entry(Integer originIndex, Map<String, Object> client, Map<String, Object> request,
            Object isDefault, Object alias, Object modelId) {
    }

    /**
     * An entry that carries no edit at all: every line of it in the file is copied as it is. Used when a
     * caller rewrites the sequence for the sake of one entry and must leave the others untouched.
     *
     * @param originIndex index of the entry in the existing {@code models.defaults}
     * @return the entry
     */
    public static ConfigFileWriter.Entry unchanged(int originIndex) {
        return new Entry(originIndex, Map.of(), Map.of(), UNCHANGED, UNCHANGED, UNCHANGED);
    }

    /**
     * Replaces the model entries under {@code models.defaults} with the given ones.
     *
     * @param file the configuration file
     * @param entries the merged entries in submitted order
     * @throws ConfigWriteException when the file cannot be edited safely or cannot be written
     */
    public static void replace(Path file, List<Entry> entries) {
        // A missing file is an empty text, not a failure: the settings page may save models before the
        // gateway has ever written the file, and the editor then creates the models.defaults section.
        String original;
        try {
            original = Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException absent) {
            original = "";
        } catch (IOException error) {
            throw new ConfigWriteException("Failed to read " + file, error);
        }
        writeAtomically(file, rewrite(original, entries));
    }

    /**
     * Produces the new text of the file without writing it.
     *
     * @param original the current text of the file
     * @param entries the merged entries in submitted order
     * @return the new text
     * @throws ConfigWriteException when the file cannot be edited safely
     */
    public static String rewrite(String original, List<Entry> entries) {
        return new ConfigFileEditor(original).apply(entries);
    }

    /**
     * Writes the text to a temporary file next to the target, then replaces the target atomically.
     *
     * @param file the file that is replaced
     * @param text the text that is written
     */
    private static void writeAtomically(Path file, String text) {
        Path temporary = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
        boolean isMoved = false;
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            isMoved = true;
        } catch (IOException error) {
            throw new ConfigWriteException("Failed to write " + file, error);
        } finally {
            if (!isMoved) {
                deleteQuietly(temporary);
            }
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Nothing more can be done here; the original file is still intact.
        }
    }
}
