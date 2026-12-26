/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Port of agent_runtime/logsetup.py (_RequestContextFilter).
 *
 * <p>Attaches the request tail to every record (default empty, so the formatter never misses the attribute).
 * In Logback the tail travels in the event's MDC map under {@link Logsetup#REQUEST_TAIL_MDC_KEY}; this filter
 * pins that map on the event at filter time (the Python filter evaluates the context variable at the same
 * point) and never rejects an event.
 *
 * @since 2026-12-18
 */
class RequestContextFilter extends Filter<ILoggingEvent> {
    @Override
    public FilterReply decide(ILoggingEvent event) {
        event.getMDCPropertyMap();
        return FilterReply.NEUTRAL;
    }
}
