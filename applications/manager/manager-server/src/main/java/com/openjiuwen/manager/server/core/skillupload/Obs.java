/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import com.openjiuwen.manager.server.infrastructure.ObsClient;
import com.openjiuwen.manager.server.infrastructure.ObsEndpointInvalidError;
import com.openjiuwen.manager.server.infrastructure.ObsNotConfiguredError;
import com.openjiuwen.manager.server.infrastructure.ObsStorageError;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/skill_upload/obs.py.
 *
 * <p>Enterprise skill upload approval: package metadata / sha256 verification on top of the basic OBS client.
 * Generic connection handling and {@code GetObject} live in {@code manager_server.infrastructure.obs}
 * ({@link com.openjiuwen.manager.server.infrastructure.Obs}).
 *
 * <p>The object-storage calls go through the small {@link Store} seam so tests can replace the client the way the
 * Python tests monkeypatch {@code _store}.
 *
 * @since 2026-12-18
 */
@Component
public class Obs {
    /** Python {@code _PACKAGE_MAX_BYTES}. */
    static final int PACKAGE_MAX_BYTES = 50 * 1024 * 1024;

    private static final Set<String> MISSING_OBJECT_CODES = Set.of("NoSuchKey", "NoSuchObject");
    private static final String SHA256_META = "x-amz-meta-sha256";
    private static final int READ_BUFFER = 8192;

    private final StoreFactory storeFactory;

    /**
     * Object storage operations used by the package reader (the Minio client calls of the Python code, bound to the
     * configured bucket).
     */
    public interface Store {
        /**
         * {@code stat_object(bucket, key).metadata}.
         *
         * @param objectKey object key
         * @return object metadata (header name to value)
         * @throws StorageError when object storage returns an S3 error
         */
        Map<String, String> statObjectMetadata(String objectKey);

        /**
         * {@code get_object(bucket, key)}; the caller closes the stream (Python {@code close()} +
         * {@code release_conn()}).
         *
         * @param objectKey object key
         * @return object content stream
         * @throws StorageError when object storage returns an S3 error
         */
        InputStream getObject(String objectKey);
    }

    /** Python {@code _store}: opens a {@link Store}; infrastructure errors are mapped to {@code SkillUpload*}. */
    @FunctionalInterface
    public interface StoreFactory {
        /**
         * Opens the store.
         *
         * @return store bound to the configured bucket
         * @throws SkillUploadUnavailableError when object storage is not configured or the endpoint is invalid
         */
        Store open();
    }

    /** S3 error with its error code (Python {@code minio.error.S3Error}). */
    public static class StorageError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;

        /**
         * Creates the error.
         *
         * @param code S3 error code such as {@code NoSuchKey}, may be {@code null}
         * @param message message
         * @param cause underlying error, may be {@code null}
         */
        public StorageError(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        /**
         * S3 error code.
         *
         * @return code, empty when unknown
         */
        public Optional<String> code() {
            return Optional.ofNullable(code).filter(text -> !text.isEmpty());
        }
    }

    /**
     * Spring constructor backed by the infrastructure OBS client.
     *
     * @param infra infrastructure object storage client factory
     */
    @Autowired
    public Obs(com.openjiuwen.manager.server.infrastructure.Obs infra) {
        Objects.requireNonNull(infra, "infra");
        this.storeFactory = () -> openInfraStore(infra);
    }

    /**
     * Constructor with an explicit store factory (tests).
     *
     * @param storeFactory store factory
     */
    public Obs(StoreFactory storeFactory) {
        this.storeFactory = Objects.requireNonNull(storeFactory, "storeFactory");
    }

    private static Store openInfraStore(com.openjiuwen.manager.server.infrastructure.Obs infra) {
        com.openjiuwen.manager.server.infrastructure.Obs.ClientAndBucket clientAndBucket;
        try {
            clientAndBucket = infra.getClient();
        } catch (ObsNotConfiguredError exc) {
            throw new SkillUploadUnavailableError("object storage is not configured", exc);
        } catch (ObsEndpointInvalidError exc) {
            throw new SkillUploadUnavailableError("object storage endpoint is invalid", exc);
        }
        ObsClient client = clientAndBucket.client();
        String bucket = clientAndBucket.bucket();
        return new Store() {
            @Override
            public Map<String, String> statObjectMetadata(String objectKey) {
                try {
                    return client.statObject(bucket, objectKey).metadata();
                } catch (ObsStorageError exc) {
                    throw new StorageError(exc.code(), exc.getMessage(), exc);
                } catch (IOException exc) {
                    throw new UncheckedIOException(exc);
                }
            }

            @Override
            public InputStream getObject(String objectKey) {
                try {
                    return client.getObject(bucket, objectKey);
                } catch (ObsStorageError exc) {
                    throw new StorageError(exc.code(), exc.getMessage(), exc);
                } catch (IOException exc) {
                    throw new UncheckedIOException(exc);
                }
            }
        };
    }

    private static SkillUploadError mapStorageError(StorageError exc) {
        Optional<String> code = exc.code();
        if (code.isPresent() && MISSING_OBJECT_CODES.contains(code.get())) {
            return new SkillUploadExpiredError("original package is no longer available; please upload again", exc);
        }
        return new SkillUploadPackageUnavailableError("object storage returned " + code.orElse("an error"), exc);
    }

    /**
     * Verifies the object metadata and the content sha256, then returns the original ZIP (Python
     * {@code fetch_package} / {@code fetch_package_sync}; the blocking variant is the only one in Java).
     *
     * @param objectKey object key
     * @param expectedSha256 declared digest {@code sha256:<hex>}
     * @return package bytes
     * @throws SkillUploadUnavailableError when object storage is not configured
     * @throws SkillUploadExpiredError when the object no longer exists
     * @throws SkillUploadPackageUnavailableError when storage fails or the content does not match the digest
     */
    public byte[] fetchPackage(String objectKey, String expectedSha256) {
        Store store = storeFactory.open();
        byte[] data;
        try {
            Map<String, String> metadata = new HashMap<>();
            Map<String, String> raw = store.statObjectMetadata(objectKey);
            if (raw != null) {
                raw.forEach((key, value) -> metadata.put(String.valueOf(key).toLowerCase(Locale.ROOT),
                    String.valueOf(value)));
            }
            if (!Objects.equals(metadata.get(SHA256_META), expectedSha256)) {
                throw new SkillUploadPackageUnavailableError("package metadata does not match the declared digest");
            }
            try (InputStream response = store.getObject(objectKey)) {
                data = readAtMost(response, PACKAGE_MAX_BYTES + 1);
            }
        } catch (SkillUploadError exc) {
            throw exc;
        } catch (StorageError exc) {
            throw mapStorageError(exc);
        } catch (IOException | UncheckedIOException exc) {
            throw new SkillUploadPackageUnavailableError("object storage is unreachable", exc);
        } catch (RuntimeException exc) {
            // Mirrors the Python top-level "except Exception": any other client failure means unreachable.
            throw new SkillUploadPackageUnavailableError("object storage is unreachable", exc);
        }

        if (data.length == 0) {
            throw new SkillUploadPackageUnavailableError("package is empty");
        }
        if (data.length > PACKAGE_MAX_BYTES) {
            throw new SkillUploadPackageUnavailableError("package is larger than the allowed limit");
        }
        String digest = "sha256:" + sha256Hex(data);
        if (!digest.equals(expectedSha256)) {
            throw new SkillUploadPackageUnavailableError("downloaded package does not match the declared digest");
        }
        return data;
    }

    private static byte[] readAtMost(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[READ_BUFFER];
        int remaining = limit;
        while (remaining > 0) {
            int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read < 0) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }
}
