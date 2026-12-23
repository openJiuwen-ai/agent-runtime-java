/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds zip files for the tests, also ones that {@link ZipOutputStream} refuses to write.
 */
final class TestZip {
    static final String SKILL = "---\nname: demo\ndescription: A demo.\n---\nBody\n";

    private static final int CENTRAL_HEADER = 0x02014b50;

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final ZipOutputStream zip;

    TestZip() {
        this(StandardCharsets.UTF_8);
    }

    TestZip(Charset names) {
        zip = new ZipOutputStream(bytes, names);
    }

    TestZip file(String name, String content) {
        return file(name, content.getBytes(StandardCharsets.UTF_8));
    }

    TestZip file(String name, byte[] content) {
        try {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content);
            zip.closeEntry();
            return this;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    TestZip directory(String name) {
        return file(name + "/", new byte[0]);
    }

    byte[] bytes() {
        try {
            zip.close();
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    Path writeTo(Path file) throws IOException {
        return Files.write(file, bytes());
    }

    /** Replaces a name by another one of the same length, in the local and in the central header. */
    static byte[] rename(byte[] zip, String name, String replacement) {
        byte[] from = name.getBytes(StandardCharsets.UTF_8);
        byte[] to = replacement.getBytes(StandardCharsets.UTF_8);
        if (from.length != to.length) {
            throw new IllegalArgumentException("names must have the same length");
        }
        for (int index = 0; index + from.length <= zip.length; index++) {
            if (ByteBuffer.wrap(zip, index, from.length).equals(ByteBuffer.wrap(from))) {
                System.arraycopy(to, 0, zip, index, to.length);
            }
        }
        return zip;
    }

    /** Overwrites the declared size of an entry. */
    static byte[] declareSize(byte[] zip, String name, int size) {
        ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        centralHeader(zip, name, offset -> buffer.putInt(offset + 24, size));
        return zip;
    }

    /** Marks an entry as a symbolic link written on Unix. */
    static byte[] markAsLink(byte[] zip, String name) {
        ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        centralHeader(zip, name, offset -> {
            buffer.put(offset + 5, (byte) 3);
            buffer.putInt(offset + 38, 0120777 << 16);
        });
        return zip;
    }

    private static void centralHeader(byte[] zip, String name, IntConsumer change) {
        ByteBuffer buffer = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        for (int offset = 0; offset + 46 <= zip.length; offset++) {
            if (buffer.getInt(offset) == CENTRAL_HEADER
                    && name.equals(new String(zip, offset + 46, buffer.getShort(offset + 28),
                            StandardCharsets.UTF_8))) {
                change.accept(offset);
                return;
            }
        }
        throw new IllegalArgumentException("no entry " + name);
    }
}
