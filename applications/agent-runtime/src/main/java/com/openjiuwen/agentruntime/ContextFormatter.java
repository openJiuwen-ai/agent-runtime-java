/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.encoder.EncoderBase;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;

/**
 * Port of agent_runtime/logsetup.py (_ContextFormatter).
 *
 * <p>Wraps the appender's existing encoder: the formatted line plus the request-context tail
 * ({@code <line> | request_id=...}). Lines without a tail are passed through byte-for-byte.
 *
 * @since 2026-12-18
 */
class ContextFormatter extends EncoderBase<ILoggingEvent> {
    private final Encoder<ILoggingEvent> base;

    /**
     * Wraps an encoder.
     *
     * @param base existing encoder
     */
    ContextFormatter(Encoder<ILoggingEvent> base) {
        this.base = base;
    }

    @Override
    public byte[] headerBytes() {
        return base.headerBytes();
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        byte[] formatted = base.encode(event);
        Map<String, String> mdc = event.getMDCPropertyMap();
        String tail = mdc == null ? null : mdc.get(Logsetup.REQUEST_TAIL_MDC_KEY);
        if (tail == null || tail.isEmpty() || formatted == null) {
            return formatted;
        }
        Charset charset = charset();
        String text = new String(formatted, charset);
        String terminator = "";
        if (text.endsWith("\r\n")) {
            terminator = "\r\n";
        } else if (text.endsWith("\n")) {
            terminator = "\n";
        }
        String line = text.substring(0, text.length() - terminator.length());
        return (line + " | " + tail + terminator).getBytes(charset);
    }

    @Override
    public byte[] footerBytes() {
        return base.footerBytes();
    }

    @Override
    public void start() {
        if (!base.isStarted()) {
            base.start();
        }
        super.start();
    }

    @Override
    public void stop() {
        base.stop();
        super.stop();
    }

    private Charset charset() {
        if (base instanceof LayoutWrappingEncoder) {
            Charset charset = ((LayoutWrappingEncoder<ILoggingEvent>) base).getCharset();
            if (charset != null) {
                return charset;
            }
        }
        return StandardCharsets.UTF_8;
    }
}
