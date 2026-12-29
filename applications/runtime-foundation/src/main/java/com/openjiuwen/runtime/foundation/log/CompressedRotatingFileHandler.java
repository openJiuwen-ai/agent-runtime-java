/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.log;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import ch.qos.logback.core.util.FileSize;

import java.io.File;

/**
 * Port of foundation/log/handler.py {@code CompressedRotatingFileHandler}.
 *
 * <p>Log rotation with compression: when the log file reaches the size limit it is rotated and the old file is
 * gzip-compressed ({@code <name>.1.gz}, older files shifted to {@code <name>.2.gz} ...), keeping the most recent
 * {@code backupCount} compressed files. Implemented as a Logback {@link RollingFileAppender} with a
 * {@link FixedWindowRollingPolicy} ({@code <name>.%i.gz}) and a {@link SizeBasedTriggeringPolicy}; with
 * {@code maxBytes <= 0} the file never rotates (Python {@code RotatingFileHandler.shouldRollover}).
 *
 * <p>This is logging-backend configuration code, so it uses Logback types directly; application code logs through
 * SLF4J only.
 *
 * @since 2026-12-18
 */
public class CompressedRotatingFileHandler extends RollingFileAppender<ILoggingEvent> {
    /**
     * Configures and starts the appender.
     *
     * @param context logger context
     * @param filename log file path (parent directories are created)
     * @param maxBytes rotation size in bytes ({@code <= 0}: never rotate)
     * @param backupCount number of compressed backups to keep
     * @param encoder event encoder (pattern, charset)
     * @return the started appender
     */
    public static CompressedRotatingFileHandler create(LoggerContext context, String filename, long maxBytes,
            int backupCount, Encoder<ILoggingEvent> encoder) {
        File file = new File(filename);
        File dir = file.getAbsoluteFile().getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw new IllegalStateException("Cannot create log directory " + dir);
        }
        CompressedRotatingFileHandler appender = new CompressedRotatingFileHandler();
        appender.setContext(context);
        appender.setName("file");
        appender.setFile(filename);
        appender.setAppend(true);
        appender.setEncoder(encoder);
        if (maxBytes > 0) {
            FixedWindowRollingPolicy rolling = new FixedWindowRollingPolicy();
            rolling.setContext(context);
            rolling.setParent(appender);
            rolling.setFileNamePattern(filename + ".%i.gz");
            rolling.setMinIndex(1);
            rolling.setMaxIndex(Math.max(1, backupCount));
            rolling.start();
            SizeBasedTriggeringPolicy<ILoggingEvent> trigger = new SizeBasedTriggeringPolicy<>();
            trigger.setContext(context);
            trigger.setMaxFileSize(new FileSize(maxBytes));
            trigger.start();
            appender.setRollingPolicy(rolling);
            appender.setTriggeringPolicy(trigger);
        } else {
            NeverRollingPolicy never = new NeverRollingPolicy(filename);
            never.setContext(context);
            never.setParent(appender);
            never.start();
            appender.setRollingPolicy(never);
            appender.setTriggeringPolicy(never);
        }
        appender.start();
        return appender;
    }
}
