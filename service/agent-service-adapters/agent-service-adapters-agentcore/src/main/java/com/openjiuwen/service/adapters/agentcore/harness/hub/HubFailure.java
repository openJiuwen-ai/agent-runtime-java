/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

/**
 * A request to a hub or a download failed. The message is fit for the user: it holds neither a credential nor the query
 * of an address.
 *
 * @since 2026-12-28
 */
public final class HubFailure extends RuntimeException {

    /** The remote side did not answer, or not in time. */
    public static final String UNAVAILABLE = "unavailable";

    /** The remote side refused the request; {@link #status()} tells how. */
    public static final String REJECTED = "rejected";

    /** The remote side does not know the asset. */
    public static final String NOT_FOUND = "not_found";

    /** The answer is not what the protocol promises. */
    public static final String MALFORMED = "malformed";

    /** The address of a download is not allowed. */
    public static final String HOST_NOT_ALLOWED = "host_not_allowed";

    /** The download exceeds the size limit. */
    public static final String TOO_LARGE = "too_large";

    /** The checksum of a download does not match. */
    public static final String CHECKSUM_MISMATCH = "checksum_mismatch";

    private static final long serialVersionUID = 1L;

    private final String code;
    private final int status;

    /**
     * Creates the failure.
     *
     * @param code one of the constants of this class
     * @param message text for the user
     * @param status HTTP status, 0 when there was no answer
     * @param cause cause, may be null
     */
    public HubFailure(String code, String message, int status, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.status = status;
    }

    /**
     * Returns what kind of failure this is.
     *
     * @return one of the constants of this class
     */
    public String code() {
        return code;
    }

    /**
     * Returns the HTTP status.
     *
     * @return the status, 0 when there was no answer
     */
    public int status() {
        return status;
    }
}
