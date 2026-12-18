/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/skill_upload/approval.py.
 *
 * <p>Enterprise per-package skill upload approval: field and freshness checks of the package descriptor.
 *
 * <p>The descriptor is forwarded by the browser and can be forged by any user; this only validates fields and the
 * object key structure. The real trust anchor is the check of the OBS object metadata and content {@code sha256}
 * performed when the package is read.
 *
 * @since 2026-12-18
 */
public final class Approval {
    /** Supported descriptor {@code schema_version}. */
    public static final int SCHEMA_VERSION = 1;

    static final int SKILL_NAME_MAX_LEN = 128;
    static final int DESCRIPTION_MAX_LEN = 1024;
    static final int VERSION_MAX_LEN = 64;
    static final int FILE_COUNT_MAX = 5000;
    static final long UNCOMPRESSED_MAX_BYTES = 100L * 1024 * 1024;
    static final long PACKAGE_MAX_BYTES = 50L * 1024 * 1024;
    static final Pattern DIGEST_RE = Pattern.compile("^sha256:[0-9a-f]{64}$");
    static final Pattern OBJECT_KEY_RE = Pattern.compile(
        "^skill-approvals/[0-9a-f]{64}/([0-9a-f]{32})/[^/\\\\\\x00]+$");
    private static final Pattern UPLOAD_ID_RE = Pattern.compile("[0-9a-f]{32}");
    private static final int OBJECT_KEY_MAX_LEN = 1024;
    private static final int FILENAME_MAX_LEN = 255;
    private static final int UPLOAD_ID_MAX_LEN = 32;
    private static final int DATE_TIME_SEPARATOR_INDEX = 10;
    private static final DateTimeFormatter ISO_FLEXIBLE = new DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .append(DateTimeFormatter.ISO_LOCAL_DATE)
        .optionalStart()
        .appendLiteral('T')
        .append(DateTimeFormatter.ISO_LOCAL_TIME)
        .optionalStart()
        .appendOffset("+HH:MM:ss", "Z")
        .optionalEnd()
        .optionalEnd()
        .toFormatter(Locale.ROOT);

    private Approval() {
    }

    /**
     * Field and freshness constraints (Python {@code validate_descriptor}), using the system UTC clock.
     *
     * @param descriptor descriptor forwarded by the browser
     * @throws SkillUploadValidationError when a constraint is violated
     */
    public static void validateDescriptor(Object descriptor) {
        validateDescriptor(descriptor, Clock.systemUTC());
    }

    /**
     * Field and freshness constraints (Python {@code validate_descriptor}).
     *
     * @param descriptor descriptor forwarded by the browser
     * @param clock time source for the expiry check
     * @throws SkillUploadValidationError when a constraint is violated
     */
    public static void validateDescriptor(Object descriptor, Clock clock) {
        if (!(descriptor instanceof Map)) {
            throw new SkillUploadValidationError("package_info must be an object");
        }
        Map<?, ?> d = (Map<?, ?>) descriptor;
        if (!pyEqualsInt(d.get("schema_version"), SCHEMA_VERSION)) {
            throw new SkillUploadValidationError("unsupported descriptor schema_version");
        }

        String uploadId = requireText(d.get("upload_id"), "upload_id", UPLOAD_ID_MAX_LEN, false);
        if (!UPLOAD_ID_RE.matcher(uploadId).matches()) {
            throw new SkillUploadValidationError("upload_id must be 32 lowercase hex chars");
        }

        validateSkillName(d.get("skill_name"));

        Object version = d.get("skill_version");
        if (version != null && pyLen(pyStr(version)) > VERSION_MAX_LEN) {
            throw new SkillUploadValidationError("skill_version is too long");
        }

        Object description = d.get("description");
        if (description != null && pyLen(pyStr(description)) > DESCRIPTION_MAX_LEN) {
            throw new SkillUploadValidationError("description is too long");
        }

        Optional<BigInteger> fileCount = strictInt(d.get("file_count"));
        if (fileCount.isEmpty()) {
            throw new SkillUploadValidationError("file_count must be an integer");
        }
        if (!inRange(fileCount.get(), 1, FILE_COUNT_MAX)) {
            throw new SkillUploadValidationError("file_count is out of range");
        }

        Optional<BigInteger> uncompressed = strictInt(d.get("uncompressed_bytes"));
        if (uncompressed.isEmpty()) {
            throw new SkillUploadValidationError("uncompressed_bytes must be an integer");
        }
        if (!inRange(uncompressed.get(), 1, UNCOMPRESSED_MAX_BYTES)) {
            throw new SkillUploadValidationError("uncompressed_bytes is out of range");
        }

        Object packageValue = d.get("package");
        if (!(packageValue instanceof Map)) {
            throw new SkillUploadValidationError("package is required");
        }
        Map<?, ?> pkg = (Map<?, ?>) packageValue;
        String filename = requireText(pkg.get("filename"), "package.filename", FILENAME_MAX_LEN, false);
        if (".".equals(filename) || "..".equals(filename) || containsAny(filename, "/\\\0")
                || filename.contains("..")) {
            throw new SkillUploadValidationError("package.filename is invalid");
        }
        Optional<BigInteger> sizeBytes = strictInt(pkg.get("size_bytes"));
        if (sizeBytes.isEmpty()) {
            throw new SkillUploadValidationError("package.size_bytes must be an integer");
        }
        if (!inRange(sizeBytes.get(), 1, PACKAGE_MAX_BYTES)) {
            throw new SkillUploadValidationError("package.size_bytes is out of range");
        }
        if (!DIGEST_RE.matcher(pyStrOrEmpty(pkg.get("sha256"))).matches()) {
            throw new SkillUploadValidationError("package.sha256 is invalid");
        }
        validateObjectKey(pkg.get("object_key"), uploadId);

        if (!DIGEST_RE.matcher(pyStrOrEmpty(d.get("digest"))).matches()) {
            throw new SkillUploadValidationError("digest is invalid");
        }

        Instant stagedAt = parseTime(d.get("staged_at"), "staged_at");
        Instant stageExpiresAt = parseTime(d.get("stage_expires_at"), "stage_expires_at");
        Instant now = clock.instant();
        if (!stageExpiresAt.isAfter(stagedAt)) {
            throw new SkillUploadValidationError("stage_expires_at must be after staged_at");
        }
        if (!stageExpiresAt.isAfter(now)) {
            throw new SkillUploadValidationError("staged package has expired; please upload again");
        }
    }

    /**
     * Validates fields and freshness, then returns a shallow copy of the descriptor (Python
     * {@code validate_package_info}), using the system UTC clock.
     *
     * @param packageInfo descriptor forwarded by the browser
     * @return shallow copy of the descriptor
     * @throws SkillUploadValidationError when a constraint is violated
     */
    public static Map<String, Object> validatePackageInfo(Object packageInfo) {
        return validatePackageInfo(packageInfo, Clock.systemUTC());
    }

    /**
     * Validates fields and freshness, then returns a shallow copy of the descriptor (Python
     * {@code validate_package_info}).
     *
     * @param packageInfo descriptor forwarded by the browser
     * @param clock time source for the expiry check
     * @return shallow copy of the descriptor
     * @throws SkillUploadValidationError when a constraint is violated
     */
    public static Map<String, Object> validatePackageInfo(Object packageInfo, Clock clock) {
        if (!(packageInfo instanceof Map)) {
            throw new SkillUploadValidationError("package_info must be an object");
        }
        validateDescriptor(packageInfo, clock);
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) packageInfo).entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    private static String requireText(Object value, String field, int maxLen, boolean allowEmpty) {
        String text = pyStrOrEmpty(value).strip();
        if (!allowEmpty && text.isEmpty()) {
            throw new SkillUploadValidationError(field + " is required");
        }
        if (pyLen(text) > maxLen) {
            throw new SkillUploadValidationError(field + " is too long");
        }
        return text;
    }

    private static Instant parseTime(Object value, String field) {
        String text = pyStrOrEmpty(value).strip();
        if (text.isEmpty()) {
            throw new SkillUploadValidationError(field + " is required");
        }
        return parseIsoInstant(text)
            .orElseThrow(() -> new SkillUploadValidationError(field + " is not ISO8601"));
    }

    private static String validateSkillName(Object value) {
        String name = requireText(value, "skill_name", SKILL_NAME_MAX_LEN, false);
        char first = name.charAt(0);
        boolean badPrefix = first == '_' || first == '.';
        boolean badSegment = ".".equals(name) || "..".equals(name) || name.contains("..");
        boolean badChar = containsAny(name, "/\\\0");
        if (badPrefix || badSegment || badChar) {
            throw new SkillUploadValidationError("skill_name is invalid");
        }
        return name;
    }

    /** The object key must sit under the approval prefix and embed the descriptor's upload_id. */
    private static String validateObjectKey(Object value, String uploadId) {
        String key = requireText(value, "package.object_key", OBJECT_KEY_MAX_LEN, false);
        Matcher match = OBJECT_KEY_RE.matcher(key);
        if (!match.matches()) {
            throw new SkillUploadValidationError("package.object_key is invalid");
        }
        if (!match.group(1).equals(uploadId)) {
            throw new SkillUploadValidationError("package.object_key does not match upload_id");
        }
        return key;
    }

    // ---- Python semantics helpers shared by this package ----

    /**
     * Python {@code datetime.fromisoformat} for the common ISO-8601 shapes; naive values are taken as UTC.
     *
     * @param raw text
     * @return parsed instant, empty when the text is not ISO-8601
     */
    static Optional<Instant> parseIsoInstant(String raw) {
        String text = raw;
        if (text.length() > DATE_TIME_SEPARATOR_INDEX && text.charAt(DATE_TIME_SEPARATOR_INDEX) == ' ') {
            text = text.substring(0, DATE_TIME_SEPARATOR_INDEX) + 'T' + text.substring(DATE_TIME_SEPARATOR_INDEX + 1);
        }
        try {
            TemporalAccessor parsed = ISO_FLEXIBLE.parseBest(text, OffsetDateTime::from, LocalDateTime::from,
                LocalDate::from);
            if (parsed instanceof OffsetDateTime) {
                return Optional.of(((OffsetDateTime) parsed).toInstant());
            }
            if (parsed instanceof LocalDateTime) {
                return Optional.of(((LocalDateTime) parsed).toInstant(ZoneOffset.UTC));
            }
            return Optional.of(((LocalDate) parsed).atStartOfDay().toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException exc) {
            return Optional.empty();
        }
    }

    /**
     * Python truthiness.
     *
     * @param value value
     * @return whether Python would treat the value as true
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).signum() != 0;
        }
        if (value instanceof BigInteger) {
            return ((BigInteger) value).signum() != 0;
        }
        if (value instanceof Double || value instanceof Float) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue() != 0L;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code str(value)} for the JSON value types (booleans print as {@code True}/{@code False}).
     *
     * @param value value
     * @return string form
     */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value value
     * @return string form, empty for falsy values
     */
    static String pyStrOrEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code len(str)}: number of code points.
     *
     * @param text text
     * @return code point count
     */
    static int pyLen(String text) {
        return text.codePointCount(0, text.length());
    }

    /**
     * Python {@code isinstance(v, int) and not isinstance(v, bool)}.
     *
     * @param value JSON value
     * @return the integer value, empty for non-integers and booleans
     */
    static Optional<BigInteger> strictInt(Object value) {
        if (value instanceof BigInteger) {
            return Optional.of((BigInteger) value);
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return Optional.of(BigInteger.valueOf(((Number) value).longValue()));
        }
        return Optional.empty();
    }

    private static boolean inRange(BigInteger value, long min, long max) {
        return value.compareTo(BigInteger.valueOf(min)) >= 0 && value.compareTo(BigInteger.valueOf(max)) <= 0;
    }

    /** Python {@code value == n} (so {@code True} and {@code 1.0} equal {@code 1}). */
    private static boolean pyEqualsInt(Object value, int expected) {
        if (value instanceof Boolean) {
            return ((Boolean) value ? 1 : 0) == expected;
        }
        if (value instanceof Number) {
            try {
                return new BigDecimal(value.toString()).compareTo(BigDecimal.valueOf(expected)) == 0;
            } catch (NumberFormatException exc) {
                // NaN / Infinity never equal an integer.
                return false;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, String chars) {
        for (int i = 0; i < chars.length(); i++) {
            if (text.indexOf(chars.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }
}
