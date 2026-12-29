/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.openjiuwen.manager.server.core.template.ExpertPackageTemplate;
import com.openjiuwen.manager.server.infrastructure.TemplateRef;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Port of manager_server/schemas/template_schemas.py (module-level functions and constants).
 *
 * <p>Request/response models of the template APIs: model_template, extension_config_template,
 * skill_prebuilt_template, permissions_template, execution_guard_template, service_config_template and
 * agent_template. The models themselves are the records of this package named after the Python classes
 * (for example {@link ModelTemplateCreateBody}); this class holds the shared validators they use.
 *
 * <p>Validators throw {@link IllegalArgumentException} with the exact Python {@code ValueError} message.
 *
 * @since 2026-12-18
 */
public final class TemplateSchemas {
    /** {@code ModelTypeLiteral}. */
    public static final List<String> MODEL_TYPE_LITERAL = List.of("default", "video", "audio", "vision", "image_gen");

    /** {@code ExtensionComponentLiteral}. */
    public static final List<String> EXTENSION_COMPONENT_LITERAL = List.of("gateway", "agent_server");

    /** {@code ExtensionHookTypeLiteral}. */
    public static final List<String> EXTENSION_HOOK_TYPE_LITERAL =
        List.of("pre_request", "post_request", "error", "schedule");

    /**
     * {@code ContainerRestartPolicyLiteral}: Kubernetes per-container restartPolicy. Only init containers support it
     * (ordinary containers follow the pod-level policy); the container template offers three choices and defaults to
     * {@code Always} (the only sensible value for resident init sidecars such as spire-helper).
     */
    public static final List<String> CONTAINER_RESTART_POLICY_LITERAL = List.of("Always", "OnFailure", "Never");

    /** {@code A2AAccessPolicyMode}. */
    public static final List<String> A2A_ACCESS_POLICY_MODE = List.of("allowlist", "denylist");

    /** {@code ExpertPackageKind}. */
    public static final List<String> EXPERT_PACKAGE_KIND = List.of("agent_template", "agent_group");

    /** Agent template {@code data} keys that only the server may write. */
    public static final List<String> PRIVATE_AGENT_TEMPLATE_KEYS = List.of("keycloak_client", "managed_agent_clients");

    /** Agent template {@code data} key reserved for the server-side operation marker. */
    public static final String AGENT_TEMPLATE_OPERATION_KEY = "_jiuwen_template_operation";

    /** Allowed source-config template kinds. */
    public static final Set<String> SOURCE_CONFIG_KINDS =
        Collections.unmodifiableSet(new LinkedHashSet<>(List.of("skill", "connector", "plugin")));

    /** Same as the database integer upper bound (signed 32-bit), {@code _SERVICE_INT_MAX}. */
    static final long SERVICE_INT_MAX = CommonSchemas.INT32_MAX;

    /** croniter field counts: 5 standard; 6 with seconds last; 7 = minute hour day month weekday second year. */
    private static final Set<Integer> CRON_FIELD_COUNTS = Set.of(5, 6, 7);

    private static final int SKILL_SOURCE_URL_MAX_LEN = 2048;

    /** HTTP header name (RFC 9110 token). Request headers live in model_template.data.headers. */
    private static final Pattern HEADER_NAME_RE = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");

    private static final int MAX_MODEL_HEADERS = 50;

    private static final int MAX_HEADER_NAME_LEN = 256;

    private static final int MAX_HEADER_VALUE_LEN = 8192;

    private static final Set<String> VALID_MCP_TRANSPORTS = Collections.unmodifiableSet(
        new LinkedHashSet<>(List.of("stdio", "sse", "http", "streamable-http", "streamable_http")));

    private static final Pattern SCHEME_RE = Pattern.compile("[A-Za-z][A-Za-z0-9+\\-.]*");

    private static final Pattern DIGITS = Pattern.compile("\\d+");

    /** croniter field ranges: minute, hour, day, month, weekday, second, year. */
    private static final int[][] CRON_RANGES = {
        {0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 7}, {0, 59}, {1970, 2099},
    };

    private static final List<String> MONTH_NAMES =
        List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");

    private static final List<String> DAY_NAMES = List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat");

    private static final int CRON_DAY_FIELD = 2;

    private static final int CRON_MONTH_FIELD = 3;

    private static final int CRON_DOW_FIELD = 4;

    private TemplateSchemas() {
    }

    // ------------------------------------------------------------------ cron (hook_config.schedule)

    /**
     * Validates {@code hook_config.schedule} like {@code croniter.is_valid} (including field value ranges).
     *
     * @param value cron text
     * @return whether it is a valid 5/6/7-field cron expression
     */
    public static boolean isValidHookSchedule(String value) {
        String text = value.strip();
        if (text.isEmpty()) {
            return false;
        }
        String[] parts = text.split("\\s+");
        if (!CRON_FIELD_COUNTS.contains(parts.length)) {
            return false;
        }
        for (int i = 0; i < parts.length; i++) {
            if (!isValidCronField(parts[i], i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Normalises a schedule: required when {@code required}; a non-empty value must be a valid cron expression.
     *
     * @param schedule raw schedule, may be {@code null}
     * @param required whether the schedule is required ({@code hook_type=schedule})
     * @return the stripped schedule, or {@code null} when empty and optional
     * @throws IllegalArgumentException with the Python message on failure
     */
    public static String normalizeHookSchedule(String schedule, boolean required) {
        String text = schedule == null ? "" : schedule.strip();
        String result = null;
        if (text.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("hook_config.schedule is required when hook_type=schedule");
            }
            return result;
        }
        if (!isValidHookSchedule(text)) {
            throw new IllegalArgumentException("hook_config.schedule must be a valid cron expression "
                + "(5/6/7 fields via croniter, e.g. '0 */5 * * *' or '0 0 */5 * * *')");
        }
        result = text;
        return result;
    }

    private static boolean isValidCronField(String expr, int index) {
        if (expr.isEmpty()) {
            return false;
        }
        for (String token : expr.split(",", -1)) {
            if (!isValidCronToken(token.toLowerCase(Locale.ROOT), index)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidCronToken(String token, int index) {
        if (token.isEmpty()) {
            return false;
        }
        int[] range = CRON_RANGES[index];
        if ("*".equals(token)) {
            return true;
        }
        if ("?".equals(token)) {
            return index == CRON_DAY_FIELD || index == CRON_DOW_FIELD;
        }
        if (index == CRON_DAY_FIELD && "l".equals(token)) {
            return true;
        }
        if (index == CRON_DOW_FIELD) {
            if (token.endsWith("l") && token.length() > 1) {
                return parseCronValue(token.substring(0, token.length() - 1), index) >= 0;
            }
            int hash = token.indexOf('#');
            if (hash >= 0) {
                int day = parseCronValue(token.substring(0, hash), index);
                String nth = token.substring(hash + 1);
                return day >= 0 && DIGITS.matcher(nth).matches() && nth.length() < 3
                    && Integer.parseInt(nth) >= 1 && Integer.parseInt(nth) <= 5;
            }
        }
        String body = token;
        int slash = token.indexOf('/');
        if (slash >= 0) {
            String step = token.substring(slash + 1);
            if (!DIGITS.matcher(step).matches() || step.length() > 9 || Integer.parseInt(step) <= 0) {
                return false;
            }
            body = token.substring(0, slash);
            if ("*".equals(body)) {
                return true;
            }
        }
        int dash = body.indexOf('-', 1);
        if (dash > 0) {
            int low = parseCronValue(body.substring(0, dash), index);
            int high = parseCronValue(body.substring(dash + 1), index);
            if (low < 0 || high < 0) {
                return false;
            }
            return low <= high || index == CRON_DOW_FIELD;
        }
        int single = parseCronValue(body, index);
        return single >= range[0] && single <= range[1];
    }

    /** Parses one cron value (number or month/day name); returns -1 when invalid or out of range. */
    private static int parseCronValue(String text, int index) {
        int[] range = CRON_RANGES[index];
        int value;
        if (DIGITS.matcher(text).matches() && text.length() < 10) {
            value = Integer.parseInt(text);
        } else if (index == CRON_MONTH_FIELD && MONTH_NAMES.contains(text)) {
            value = MONTH_NAMES.indexOf(text) + 1;
        } else if (index == CRON_DOW_FIELD && DAY_NAMES.contains(text)) {
            value = DAY_NAMES.indexOf(text);
        } else {
            return -1;
        }
        return value >= range[0] && value <= range[1] ? value : -1;
    }

    // ------------------------------------------------------------------ URL validators

    /**
     * {@code _validate_http_url}: must be a valid http(s) URL with a host.
     *
     * @param value URL text
     * @return the same value
     * @throws IllegalArgumentException {@code must be a valid http(s) URL}
     */
    static String validateHttpUrl(String value) {
        UrlParts parsed = urlsplit(value);
        if (!("http".equals(parsed.scheme) || "https".equals(parsed.scheme)) || parsed.netloc.isEmpty()) {
            throw new IllegalArgumentException("must be a valid http(s) URL");
        }
        return value;
    }

    /**
     * {@code _validate_a2a_card_path}: the card address must be an absolute same-origin path; switching origin and
     * parent-directory traversal are forbidden.
     *
     * @param value path text
     * @return the same value
     * @throws IllegalArgumentException with the Python message
     */
    static String validateA2aCardPath(String value) {
        if (!value.startsWith("/") || value.startsWith("//") || value.contains("\\")) {
            throw new IllegalArgumentException("must be an absolute same-origin path starting with a single '/'");
        }
        UrlParts parsed = urlsplit(value);
        if (!parsed.scheme.isEmpty() || !parsed.netloc.isEmpty() || !parsed.query.isEmpty()
            || !parsed.fragment.isEmpty()) {
            throw new IllegalArgumentException("must not contain a scheme, host, query, or fragment");
        }
        String decodedPath = unquote(parsed.path);
        if (decodedPath.startsWith("//") || decodedPath.contains("\\")) {
            throw new IllegalArgumentException("must remain a same-origin path after URL decoding");
        }
        List<String> decodedSegments = Arrays.asList(decodedPath.split("/", -1));
        if (decodedSegments.contains("..")) {
            throw new IllegalArgumentException("must not contain parent-directory segments");
        }
        return value;
    }

    /**
     * {@code _optional_skill_source_url}: an empty string means "not provided"; otherwise an http(s) URL.
     *
     * @param value raw value
     * @return the stripped URL, or {@code null}
     * @throws IllegalArgumentException with the Python message
     */
    static Object optionalSkillSourceUrl(Object value) {
        Object result = null;
        if (value == null) {
            return result;
        }
        String text = PyCompat.str(value).strip();
        if (text.isEmpty()) {
            return result;
        }
        if (text.codePointCount(0, text.length()) > SKILL_SOURCE_URL_MAX_LEN) {
            throw new IllegalArgumentException("package_url must be at most 2048 characters");
        }
        result = validateHttpUrl(text);
        return result;
    }

    /** Port of manager_server/schemas/template_schemas.py (the {@code urlsplit} result its validators read). */
    private record UrlParts(String scheme, String netloc, String path, String query, String fragment) {
    }

    /** Port of Python {@code urllib.parse.urlsplit} (the parts the validators read). */
    private static UrlParts urlsplit(String input) {
        String url = stripLeadingC0(input).replace("\t", "").replace("\r", "").replace("\n", "");
        String scheme = "";
        int colon = url.indexOf(':');
        if (colon > 0 && SCHEME_RE.matcher(url.substring(0, colon)).matches()) {
            scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
            url = url.substring(colon + 1);
        }
        String netloc = "";
        if (url.startsWith("//")) {
            int delim = url.length();
            for (char c : new char[] {'/', '?', '#'}) {
                int pos = url.indexOf(c, 2);
                if (pos >= 0) {
                    delim = Math.min(delim, pos);
                }
            }
            netloc = url.substring(2, delim);
            url = url.substring(delim);
            if ((netloc.contains("[") && !netloc.contains("]")) || (netloc.contains("]") && !netloc.contains("["))) {
                throw new IllegalArgumentException("Invalid IPv6 URL");
            }
        }
        String fragment = "";
        int hash = url.indexOf('#');
        if (hash >= 0) {
            fragment = url.substring(hash + 1);
            url = url.substring(0, hash);
        }
        String query = "";
        int question = url.indexOf('?');
        if (question >= 0) {
            query = url.substring(question + 1);
            url = url.substring(0, question);
        }
        return new UrlParts(scheme, netloc, url, query, fragment);
    }

    private static String stripLeadingC0(String text) {
        int i = 0;
        while (i < text.length() && text.charAt(i) <= ' ') {
            i++;
        }
        return text.substring(i);
    }

    /** Port of Python {@code urllib.parse.unquote} (UTF-8, errors="replace"). */
    private static String unquote(String text) {
        if (text.indexOf('%') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length()
                && isHex(text.charAt(i + 1)) && isHex(text.charAt(i + 2))) {
                pending.write(Integer.parseInt(text.substring(i + 1, i + 3), 16));
                i += 3;
                continue;
            }
            flushBytes(out, pending);
            out.append(c);
            i++;
        }
        flushBytes(out, pending);
        return out.toString();
    }

    private static boolean isHex(char c) {
        return Character.digit(c, 16) >= 0 && c < 128;
    }

    private static void flushBytes(StringBuilder out, ByteArrayOutputStream pending) {
        if (pending.size() == 0) {
            return;
        }
        try {
            out.append(StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(pending.toByteArray())));
        } catch (CharacterCodingException ex) {
            throw new IllegalStateException("UTF-8 decoding with REPLACE cannot fail", ex);
        }
        pending.reset();
    }

    // ------------------------------------------------------------------ model_template.data.headers

    /**
     * Validates and normalises {@code data.headers}; returns the input unchanged when the key is absent.
     *
     * @param value raw {@code data}
     * @return normalised data, or {@code null} when it ends up empty / was {@code None}
     * @throws IllegalArgumentException with the Python message
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalizeModelTemplateData(Object value) {
        Map<String, Object> result = null;
        if (value == null) {
            return result;
        }
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException("data must be an object");
        }
        Map<String, Object> source = (Map<String, Object>) value;
        if (!source.containsKey("headers")) {
            return source;
        }
        Object headers = source.get("headers");
        Map<String, Object> data = new LinkedHashMap<>(source);
        if (headers == null) {
            data.remove("headers");
            return data.isEmpty() ? result : data;
        }
        if (!(headers instanceof Map<?, ?> headerMap)) {
            throw new IllegalArgumentException("data.headers must be an object");
        }
        if (headerMap.size() > MAX_MODEL_HEADERS) {
            throw new IllegalArgumentException("data.headers supports at most " + MAX_MODEL_HEADERS + " entries");
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        Set<String> seenNames = new HashSet<>();
        for (Map.Entry<?, ?> entry : headerMap.entrySet()) {
            Object rawName = entry.getKey();
            Object rawValue = entry.getValue();
            String name = PyCompat.str(rawName).strip();
            if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_HEADER_NAME_LEN
                || !HEADER_NAME_RE.matcher(name).matches()) {
                throw new IllegalArgumentException("invalid header name: " + PyCompat.repr(rawName));
            }
            String folded = name.toLowerCase(Locale.ROOT);
            if (seenNames.contains(folded)) {
                throw new IllegalArgumentException("duplicate header name: " + name);
            }
            seenNames.add(folded);
            if (!(rawValue instanceof String text)) {
                throw new IllegalArgumentException("header " + name + " value must be a string");
            }
            if (text.contains("\r") || text.contains("\n")
                || text.codePointCount(0, text.length()) > MAX_HEADER_VALUE_LEN) {
                throw new IllegalArgumentException("invalid header value for " + name);
            }
            normalized.put(name, text);
        }
        if (!normalized.isEmpty()) {
            data.put("headers", normalized);
        } else {
            data.remove("headers");
        }
        return data.isEmpty() ? result : data;
    }

    // ------------------------------------------------------------------ agent template data

    /**
     * {@code validate_agent_template_data}: rejects server-managed keys and checks {@code custom_config}.
     *
     * @param data agent template data, may be {@code null}
     * @return the same data
     * @throws IllegalArgumentException with the Python message
     */
    public static Map<String, Object> validateAgentTemplateData(Map<String, Object> data) {
        List<String> keys = new ArrayList<>(PRIVATE_AGENT_TEMPLATE_KEYS);
        keys.add(AGENT_TEMPLATE_OPERATION_KEY);
        for (String key : keys) {
            if (data != null && data.containsKey(key)) {
                throw new IllegalArgumentException("data." + key + " is managed by the server");
            }
        }
        if (data != null && data.containsKey("custom_config")) {
            Object config = data.get("custom_config");
            boolean ok = config instanceof List<?>;
            if (ok) {
                for (Object item : (List<?>) config) {
                    if (!(item instanceof Map)) {
                        ok = false;
                        break;
                    }
                }
            }
            if (!ok) {
                throw new IllegalArgumentException("data.custom_config must be an array of JSON objects");
            }
        }
        return data;
    }

    // ------------------------------------------------------------------ MCP template

    /**
     * Validates {@code mcp_entry} of an MCP template (aligned with the servers[] structure, but without the
     * entry-level {@code enabled}: the enterprise switch is the template row's {@code enabled}; an
     * {@code mcp_entry.enabled} on input is dropped to avoid two switches).
     *
     * @param entry raw entry
     * @return normalised copy
     * @throws IllegalArgumentException with the Python message
     */
    public static Map<String, Object> validateMcpEntry(Object entry) {
        if (!(entry instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("mcp_entry must be a JSON object");
        }
        Map<String, Object> normalized = copyStringKeys(map);
        normalized.remove("enabled");
        String name = PyCompat.str(normalized.getOrDefault("name", "")).strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("mcp_entry.name is required");
        }
        String transport = PyCompat.str(normalized.getOrDefault("transport", "")).strip().toLowerCase(Locale.ROOT);
        if (!VALID_MCP_TRANSPORTS.contains(transport)) {
            throw new IllegalArgumentException(
                "mcp_entry.transport must be one of: " + String.join(", ", new TreeSet<>(VALID_MCP_TRANSPORTS)));
        }
        if ("stdio".equals(transport)) {
            String command = PyCompat.str(normalized.getOrDefault("command", "")).strip();
            if (command.isEmpty()) {
                throw new IllegalArgumentException("mcp_entry.command is required for stdio transport");
            }
        } else {
            String url = PyCompat.str(normalized.getOrDefault("url", "")).strip();
            if (url.isEmpty()) {
                throw new IllegalArgumentException("mcp_entry.url is required for remote MCP transport");
            }
        }
        normalized.put("name", name);
        normalized.put("transport", transport);
        return normalized;
    }

    // ------------------------------------------------------------------ source config template

    /**
     * {@code validate_source_kind}.
     *
     * @param kind raw kind, may be {@code null}
     * @return lower-cased kind
     * @throws IllegalArgumentException when not one of skill / connector / plugin
     */
    public static String validateSourceKind(String kind) {
        String value = (kind == null ? "" : kind).strip().toLowerCase(Locale.ROOT);
        if (!SOURCE_CONFIG_KINDS.contains(value)) {
            throw new IllegalArgumentException(
                "kind must be one of: " + String.join(", ", new TreeSet<>(SOURCE_CONFIG_KINDS)));
        }
        return value;
    }

    /**
     * {@code validate_source_entry}.
     *
     * @param entry raw entry
     * @return normalised copy
     * @throws IllegalArgumentException with the Python message
     */
    public static Map<String, Object> validateSourceEntry(Object entry) {
        if (!(entry instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("source_entry must be a JSON object");
        }
        Map<String, Object> normalized = copyStringKeys(map);
        String sourceId = PyCompat.str(PyCompat.or(normalized.get("source_id"), "")).strip();
        String providerType = PyCompat.str(PyCompat.or(normalized.get("provider_type"), "")).strip();
        if (sourceId.isEmpty()) {
            throw new IllegalArgumentException("source_entry.source_id is required");
        }
        if (providerType.isEmpty()) {
            throw new IllegalArgumentException("source_entry.provider_type is required");
        }
        normalized.put("source_id", sourceId);
        normalized.put("provider_type", providerType);
        if (normalized.containsKey("enabled")) {
            normalized.put("enabled", PyCompat.truthy(normalized.get("enabled")));
        }
        if (normalized.containsKey("priority") && normalized.get("priority") != null) {
            normalized.put("priority", pyInt(normalized.get("priority")));
        }
        if (normalized.containsKey("capabilities") && normalized.get("capabilities") != null) {
            Object caps = normalized.get("capabilities");
            if (!(caps instanceof Collection<?> capList)) {
                throw new IllegalArgumentException("source_entry.capabilities must be an array");
            }
            List<String> cleaned = new ArrayList<>();
            for (Object item : capList) {
                String text = PyCompat.str(item).strip();
                if (!text.isEmpty()) {
                    cleaned.add(text);
                }
            }
            normalized.put("capabilities", cleaned);
        }
        if (normalized.containsKey("options") && normalized.get("options") != null
            && !(normalized.get("options") instanceof Map)) {
            throw new IllegalArgumentException("source_entry.options must be an object");
        }
        if (normalized.containsKey("download_policy") && normalized.get("download_policy") != null) {
            if (!(normalized.get("download_policy") instanceof Map<?, ?> rawPolicy)) {
                throw new IllegalArgumentException("source_entry.download_policy must be an object");
            }
            Map<String, Object> policy = copyStringKeys(rawPolicy);
            Object hosts = policy.get("allowed_hosts");
            if (hosts == null) {
                throw new IllegalArgumentException("source_entry.download_policy.allowed_hosts is required");
            }
            if (!(hosts instanceof List<?> hostList)) {
                throw new IllegalArgumentException("source_entry.download_policy.allowed_hosts must be an array");
            }
            List<String> cleanedHosts = new ArrayList<>();
            for (Object item : hostList) {
                String text = PyCompat.str(item).strip();
                if (!text.isEmpty()) {
                    cleanedHosts.add(text);
                }
            }
            if (cleanedHosts.isEmpty()) {
                throw new IllegalArgumentException("source_entry.download_policy.allowed_hosts must not be empty");
            }
            policy.put("allowed_hosts", cleanedHosts);
            normalized.put("download_policy", policy);
        } else {
            throw new IllegalArgumentException("source_entry.download_policy.allowed_hosts is required");
        }
        if (normalized.containsKey("verify_ssl") && normalized.get("verify_ssl") != null
            && !(normalized.get("verify_ssl") instanceof Boolean)) {
            throw new IllegalArgumentException("source_entry.verify_ssl must be a boolean");
        }
        if (normalized.containsKey("allow_insecure_http") && normalized.get("allow_insecure_http") != null
            && !(normalized.get("allow_insecure_http") instanceof Boolean)) {
            throw new IllegalArgumentException("source_entry.allow_insecure_http must be a boolean");
        }
        for (String key : List.of("endpoint_ref", "auth_ref")) {
            if (normalized.containsKey(key) && normalized.get(key) != null) {
                String text = PyCompat.str(normalized.get(key)).strip();
                normalized.put(key, text.isEmpty() ? null : text);
            }
        }
        return normalized;
    }

    /** Python {@code int(value)} for the source_entry priority (int, integral float, or decimal string). */
    private static Object pyInt(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        if (PyCompat.isInt(value)) {
            return PyCompat.normalizeInt(value);
        }
        if (value instanceof Number number) {
            double asDouble = number.doubleValue();
            if (Double.isNaN(asDouble) || Double.isInfinite(asDouble)) {
                throw new IllegalArgumentException("source_entry.priority must be an integer");
            }
            return PyCompat.normalizeInt(new java.math.BigDecimal(asDouble).toBigInteger());
        }
        if (value instanceof String text) {
            String trimmed = text.strip();
            if (Pattern.matches("[+-]?\\d+(_\\d+)*", trimmed)) {
                return PyCompat.normalizeInt(new java.math.BigInteger(trimmed.replace("_", "")));
            }
        }
        throw new IllegalArgumentException("source_entry.priority must be an integer");
    }

    private static Map<String, Object> copyStringKeys(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    // ------------------------------------------------------------------ field hooks

    /**
     * {@code TemplateRefField}: {@code BeforeValidator(normalize_template_ref)}.
     *
     * @param value raw {@code template_ref}
     * @return normalised {@code {slot: [ref, ...]}}
     */
    static Object normalizeTemplateRefField(Object value) {
        return TemplateRef.normalizeTemplateRef(value);
    }

    /**
     * {@code OptionalTemplateRefField}: {@code BeforeValidator(normalize_template_ref_optional)}; {@code None} is
     * kept (a PATCH that does not touch the field).
     *
     * @param value raw {@code template_ref}
     * @return normalised map, or {@code null}
     */
    static Object normalizeTemplateRefOptionalField(Object value) {
        Object result = null;
        if (value != null) {
            result = TemplateRef.normalizeTemplateRef(value);
        }
        return result;
    }

    /**
     * {@code deduplicate_members}: {@code list(dict.fromkeys(value))}.
     *
     * @param value member template ids
     * @return de-duplicated ids in first-seen order
     */
    static List<String> deduplicateMembers(List<String> value) {
        return new ArrayList<>(new LinkedHashSet<>(value));
    }

    /**
     * {@code SourceConfigTemplateListQuery._validate_kind}: blank means "no filter", otherwise a valid kind.
     *
     * @param value raw kind filter (not null)
     * @return normalised kind, or {@code null} when blank
     */
    static String validateSourceKindFilter(String value) {
        String stripped = value.strip();
        String result = null;
        if (!stripped.isEmpty()) {
            result = validateSourceKind(stripped);
        }
        return result;
    }

    // ------------------------------------------------------------------ expert packages

    /**
     * {@code _assign_normalized_packages}: de-duplicates packages by (kind, asset_id) and rejects hidden or invalid
     * Hub identifiers (delegates to {@code core/template/expert_package_template.normalize_package_items}).
     *
     * @param packages validated package items, may be {@code null}
     * @return normalised items, or {@code null} when {@code packages} is {@code null}
     * @throws IllegalArgumentException with the Python message
     */
    static List<ExpertPackageItem> normalizePackages(List<ExpertPackageItem> packages) {
        List<ExpertPackageItem> result = null;
        if (packages == null) {
            return result;
        }
        List<Map<String, Object>> raw = new ArrayList<>();
        for (ExpertPackageItem item : packages) {
            raw.add(item.modelDump());
        }
        result = new ArrayList<>();
        for (Map<String, String> item : ExpertPackageTemplate.normalizePackageItems(raw)) {
            result.add(ExpertPackageItem.modelValidate(item));
        }
        return result;
    }
}
