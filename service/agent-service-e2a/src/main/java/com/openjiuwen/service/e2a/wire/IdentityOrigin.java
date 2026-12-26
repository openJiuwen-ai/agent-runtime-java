/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

/**
 * Identity origin of a frame: who triggered the request.
 *
 * <p>The wire form is the lower-case value. An unknown or absent value resolves to {@link #USER} on an envelope
 * and to {@link #AGENT} on a response.
 *
 * @since 2026-12-18
 */
public enum IdentityOrigin {

    /** Raised by the runtime itself. */
    SYSTEM("system"),

    /** Raised by the end user. */
    USER("user"),

    /** Raised by the agent. */
    AGENT("agent"),

    /** Raised by an internal service. */
    SERVICE("service");

    private final String value;

    IdentityOrigin(String value) {
        this.value = value;
    }

    /**
     * Resolve a raw wire value.
     *
     * @param raw raw value, may be null or blank
     * @param fallback value returned when {@code raw} does not match a known origin
     * @return the matching origin, or {@code fallback}
     */
    public static IdentityOrigin fromRaw(Object raw, IdentityOrigin fallback) {
        IdentityOrigin result = fallback == null ? USER : fallback;
        if (raw == null) {
            return result;
        }
        String text = String.valueOf(raw);
        for (IdentityOrigin origin : values()) {
            if (origin.value.equals(text)) {
                return origin;
            }
        }
        return result;
    }

    /**
     * Resolve a raw wire value with {@link #USER} as the fallback.
     *
     * @param raw raw value, may be null
     * @return the matching origin, or {@link #USER}
     */
    public static IdentityOrigin fromRaw(Object raw) {
        return fromRaw(raw, USER);
    }

    /**
     * Text form used on the wire and in frame maps.
     *
     * @return the lower-case wire value
     */
    public String value() {
        return value;
    }
}
