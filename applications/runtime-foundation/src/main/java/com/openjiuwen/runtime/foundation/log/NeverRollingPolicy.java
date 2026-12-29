/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.log;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingPolicyBase;
import ch.qos.logback.core.rolling.TriggeringPolicy;

import java.io.File;

/**
 * Rolling and triggering policy that never rotates (Python {@code RotatingFileHandler} with {@code maxBytes=0}).
 *
 * @since 2026-12-18
 */
final class NeverRollingPolicy extends RollingPolicyBase implements TriggeringPolicy<ILoggingEvent> {
    private final String activeFile;

    NeverRollingPolicy(String activeFile) {
        this.activeFile = activeFile;
    }

    @Override
    public void rollover() {
        // Never rotates.
    }

    @Override
    public String getActiveFileName() {
        return activeFile;
    }

    @Override
    public boolean isTriggeringEvent(File activeFile, ILoggingEvent event) {
        return false;
    }
}
