/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/** Reads at most the configured number of body bytes plus one overflow probe. */
final class LimitedBodyInputStream extends InputStream {
    private final InputStream source;
    private final byte[] singleByte = new byte[1];
    private long remaining;
    private boolean exceeded;
    private boolean eof;

    LimitedBodyInputStream(InputStream source, long limit) {
        this.source = source;
        this.remaining = limit;
    }

    @Override
    public int read() throws IOException {
        return read(singleByte, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(singleByte[0]);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (length == 0) {
            return 0;
        }
        if (exceeded) {
            throw new BodyLimitExceededException();
        }
        if (eof) {
            return -1;
        }
        if (remaining == 0) {
            if (source.read() != -1) {
                exceeded = true;
                throw new BodyLimitExceededException();
            }
            eof = true;
            return -1;
        }
        int count = source.read(buffer, offset, (int) Math.min(length, remaining));
        if (count == -1) {
            eof = true;
        } else {
            remaining -= count;
        }
        return count;
    }

    static final class BodyLimitExceededException extends IOException {
        private static final long serialVersionUID = 1L;
    }
}
