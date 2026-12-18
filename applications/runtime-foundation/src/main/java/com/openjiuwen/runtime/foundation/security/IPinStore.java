/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Optional;

/**
 * Port of foundation/security/link_auth.py {@code IPinStore}: synchronous fingerprint pin store
 * ({@code iss -> fingerprint}). Used for in-process TOFU; the persistent, database-backed binding
 * lives in the management layer.
 *
 * @since 2026-12-18
 */
public interface IPinStore {
    /**
     * Pinned fingerprint of an issuer.
     *
     * @param iss issuer
     * @return fingerprint, empty when not pinned yet
     */
    Optional<String> pinned(String iss);

    /**
     * Records the fingerprint of an issuer.
     *
     * @param iss issuer
     * @param fp fingerprint
     */
    void remember(String iss, String fp);
}
