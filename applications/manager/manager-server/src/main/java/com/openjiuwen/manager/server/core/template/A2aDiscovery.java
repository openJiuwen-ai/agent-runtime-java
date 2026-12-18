/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;
import com.openjiuwen.manager.server.security.LinkMtlsClientContext;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Port of manager_server/core/template/a2a_discovery.py.
 *
 * <p>Server-side discovery of outbound A2A Agent Cards. The card URL is normalized and validated, its host is
 * resolved once and checked against the network access policy (public addresses only, optionally RFC 1918 private
 * networks, optionally plain HTTP), and the card is then fetched from the pinned address (no DNS re-resolution,
 * TLS SNI and certificate verification against the original host name, no redirects, no proxies). Fetched cards
 * are kept as short-lived candidates in the {@code a2a_outbound_discovery} table.
 *
 * @since 2026-12-18
 */
@Component
public class A2aDiscovery {
    /** Python {@code DEFAULT_CARD_PATH}. */
    public static final String DEFAULT_CARD_PATH = "/.well-known/agent-card.json";

    /** Python {@code DISCOVERY_TTL_SECONDS}. */
    public static final int DISCOVERY_TTL_SECONDS = 600;

    /** Python {@code MAX_CARD_BYTES}. */
    public static final int MAX_CARD_BYTES = 1_048_576;

    /** Python {@code MAX_DISCOVERY_CANDIDATES}. */
    public static final int MAX_DISCOVERY_CANDIDATES = 100;

    private static final String DISCOVERY_TABLE = TemplateModels.A2A_OUTBOUND_DISCOVERY_TABLE_DEF.tableName();

    /** httpx {@code timeout=10}: connect and read timeouts in milliseconds. */
    private static final int HTTP_TIMEOUT_MS = 10_000;

    private static final int MAX_HEADER_LINE = 65_536;
    private static final int MAX_HEADER_COUNT = 200;

    /** Python {@code _PRIVATE_NETWORKS}: RFC 1918 networks. */
    private static final List<Cidr> PRIVATE_NETWORKS = List.of(
            Cidr.parse("10.0.0.0/8"), Cidr.parse("172.16.0.0/12"), Cidr.parse("192.168.0.0/16"));

    /** CPython {@code IPv4Address._constants._private_networks} (3.11.10+/3.12.4+/3.13). */
    private static final List<Cidr> IPV4_NOT_GLOBAL = List.of(
            Cidr.parse("0.0.0.0/8"), Cidr.parse("10.0.0.0/8"), Cidr.parse("127.0.0.0/8"),
            Cidr.parse("169.254.0.0/16"), Cidr.parse("172.16.0.0/12"), Cidr.parse("192.0.0.0/24"),
            Cidr.parse("192.0.0.170/31"), Cidr.parse("192.0.2.0/24"), Cidr.parse("192.168.0.0/16"),
            Cidr.parse("198.18.0.0/15"), Cidr.parse("198.51.100.0/24"), Cidr.parse("203.0.113.0/24"),
            Cidr.parse("240.0.0.0/4"), Cidr.parse("255.255.255.255/32"));

    /** CPython {@code _private_networks_exceptions} for IPv4. */
    private static final List<Cidr> IPV4_PRIVATE_EXCEPTIONS = List.of(
            Cidr.parse("192.0.0.9/32"), Cidr.parse("192.0.0.10/32"));

    /** CPython {@code IPv4Address.is_global}: the shared address space is never global. */
    private static final Cidr IPV4_SHARED = Cidr.parse("100.64.0.0/10");

    /** CPython {@code IPv6Address._constants._private_networks}. */
    private static final List<Cidr> IPV6_PRIVATE = List.of(
            Cidr.parse("::1/128"), Cidr.parse("::/128"), Cidr.parse("::ffff:0:0/96"), Cidr.parse("64:ff9b:1::/48"),
            Cidr.parse("100::/64"), Cidr.parse("2001::/23"), Cidr.parse("2001:db8::/32"), Cidr.parse("2002::/16"),
            Cidr.parse("fc00::/7"), Cidr.parse("fe80::/10"));

    /** CPython {@code _private_networks_exceptions} for IPv6. */
    private static final List<Cidr> IPV6_PRIVATE_EXCEPTIONS = List.of(
            Cidr.parse("2001:1::1/128"), Cidr.parse("2001:1::2/128"), Cidr.parse("2001:3::/32"),
            Cidr.parse("2001:4:112::/48"), Cidr.parse("2001:20::/28"), Cidr.parse("2001:30::/28"));

    private static final Pattern IPV_FUTURE = Pattern.compile("v[a-fA-F0-9]+\\..+", Pattern.DOTALL);
    private static final Pattern IPV4_LITERAL = Pattern.compile("[0-9]+(\\.[0-9]+){3}");
    private static final Pattern IPV6_LITERAL_CHARS = Pattern.compile("[0-9A-Fa-f:.]+(%.+)?", Pattern.DOTALL);
    private static final String SCHEME_CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-.";

    /** JSON reader matching {@code json.loads}: NaN/Infinity accepted, trailing garbage rejected. */
    private static final ObjectMapper CARD_JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.ALLOW_NON_NUMERIC_NUMBERS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final DbHandler handler;
    private final A2ADiscoverySettingsService settingsService;
    private final Clock clock;

    /**
     * Creates the component.
     *
     * @param handler database handler
     * @param settingsService discovery network settings
     * @param clock optional clock bean; defaults to the UTC system clock
     */
    public A2aDiscovery(DbHandler handler, A2ADiscoverySettingsService settingsService, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.settingsService = settingsService;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    // ------------------------------------------------------------------ URL normalization

    /**
     * Python {@code _normalize_url}: validates the discovery URL and derives the source URL, card path and card URL.
     *
     * <p>When {@code cardPath} is null and the URL has a non-root path, the URL itself is the card URL; otherwise the
     * card path ({@value #DEFAULT_CARD_PATH} by default) is resolved against the source URL.
     *
     * @param url discovery URL
     * @param cardPath optional card path
     * @return {@code [source_url, card_path, card_url]}
     * @throws A2ADiscoveryError {@code DISCOVERY_URL_INVALID}
     */
    public static List<String> normalizeUrl(String url, String cardPath) {
        String text = url == null ? "" : url.strip();
        SplitUrl parts;
        Integer port;
        try {
            parts = SplitUrl.split(text, "");
            port = parts.port();
        } catch (IllegalArgumentException exc) {
            throw new A2ADiscoveryError("DISCOVERY_URL_INVALID", "invalid discovery URL", exc);
        }
        String scheme = parts.scheme.toLowerCase(Locale.ROOT);
        String hostname = parts.hostname();
        if (text.isEmpty()
                || text.length() > 2048
                || !("http".equals(scheme) || "https".equals(scheme))
                || hostname == null
                || isNonEmpty(parts.username())
                || isNonEmpty(parts.password())
                || !parts.query.isEmpty()
                || !parts.fragment.isEmpty()) {
            throw new A2ADiscoveryError("DISCOVERY_URL_INVALID", "invalid discovery URL");
        }
        String host = rstrip(hostname.toLowerCase(Locale.ROOT), '.');
        int defaultPort = "https".equals(scheme) ? 443 : 80;
        String netloc = host.contains(":") ? "[" + host + "]" : host;
        if (port != null && port != 0 && port != defaultPort) {
            netloc = netloc + ":" + port;
        }
        String path = parts.path.isEmpty() ? "/" : parts.path;
        boolean directCard = cardPath == null && !"/".equals(path);
        String normalizedPath;
        if (directCard) {
            normalizedPath = path;
        } else {
            normalizedPath = (cardPath == null || cardPath.isEmpty() ? DEFAULT_CARD_PATH : cardPath).strip();
        }
        String decodedPath = unquote(normalizedPath);
        if (!normalizedPath.startsWith("/")
                || normalizedPath.startsWith("//")
                || normalizedPath.contains("\\")
                || normalizedPath.contains("?")
                || normalizedPath.contains("#")
                || decodedPath.startsWith("//")
                || decodedPath.contains("\\")
                || List.of(decodedPath.split("/", -1)).contains("..")) {
            throw new A2ADiscoveryError("DISCOVERY_URL_INVALID", "invalid Agent Card path");
        }
        String sourcePath;
        if (directCard) {
            sourcePath = "/";
        } else {
            String stripped = rstrip(path, '/');
            sourcePath = stripped.isEmpty() ? "/" : stripped;
        }
        String sourceUrl = urlunsplit(scheme, netloc, sourcePath, "", "");
        String cardUrl = directCard
                ? urlunsplit(scheme, netloc, normalizedPath, "", "")
                : urljoin(rstrip(sourceUrl, '/') + "/", lstrip(normalizedPath, '/'));
        return List.of(sourceUrl, normalizedPath, cardUrl);
    }

    // ------------------------------------------------------------------ network policy

    /**
     * Python {@code _validate_target}: resolves the URL host once and enforces the network access policy.
     *
     * <p>Allowed: all resolved addresses global; or, with {@code allowPrivateNetwork}, all addresses inside RFC 1918
     * networks. Plain HTTP requires {@code allowHttp}, and for public targets additionally {@code allowPublicHttp}.
     *
     * @param url target URL
     * @param allowHttp allow plain HTTP at all
     * @param allowPrivateNetwork allow RFC 1918 targets
     * @param allowPublicHttp allow plain HTTP to public targets
     * @return {@code (host, pinned_address)}: the lower-cased host and the first resolved address (sorted as text)
     * @throws A2ADiscoveryError {@code DISCOVERY_BLOCKED} or {@code CARD_FETCH_FAILED}
     */
    public Map.Entry<String, String> validateTarget(String url, boolean allowHttp, boolean allowPrivateNetwork,
            boolean allowPublicHttp) {
        SplitUrl parts = SplitUrl.split(url, "");
        Integer explicitPort = parts.port();
        if (explicitPort == null || explicitPort == 0) {
            explicitPort = "https".equals(parts.scheme) ? 443 : 80;
        }
        if ("http".equals(parts.scheme) && !allowHttp) {
            throw new A2ADiscoveryError("DISCOVERY_BLOCKED", "discovery requires HTTPS");
        }
        String hostname = parts.hostname();
        InetAddress[] rows;
        try {
            rows = resolve(hostname, explicitPort);
        } catch (UnknownHostException exc) {
            throw new A2ADiscoveryError("CARD_FETCH_FAILED", "Agent Card host cannot be resolved", exc);
        }
        TreeSet<String> addressSet = new TreeSet<>();
        for (InetAddress row : rows) {
            addressSet.add(formatAddress(row));
        }
        List<String> addresses = new ArrayList<>(addressSet);
        List<InetAddress> resolved = new ArrayList<>();
        for (InetAddress row : rows) {
            resolved.add(row);
        }
        boolean publicOnly = !resolved.isEmpty() && resolved.stream().allMatch(A2aDiscovery::isGlobal);
        boolean privateOnly = !resolved.isEmpty() && resolved.stream().allMatch(A2aDiscovery::inPrivateNetworks);
        if (!(publicOnly || (allowPrivateNetwork && privateOnly))) {
            throw new A2ADiscoveryError("DISCOVERY_BLOCKED", "target address is not allowed by network access policy");
        }
        if ("http".equals(parts.scheme) && publicOnly && !allowPublicHttp) {
            throw new A2ADiscoveryError("DISCOVERY_BLOCKED", "discovery requires HTTPS");
        }
        String host = rstrip(String.valueOf(hostname).toLowerCase(Locale.ROOT), '.');
        return Map.entry(host, addresses.get(0));
    }

    /**
     * Resolves a host name for a TCP port (Python {@code loop.getaddrinfo(host, port, type=SOCK_STREAM)}, where
     * {@code port} is the explicit URL port or the scheme default 443/80). The JDK resolver is port independent, so
     * the default delegates to {@link #resolve(String)}. Overridable for tests (Python patches {@code getaddrinfo}).
     *
     * @param hostname host name or IP literal
     * @param port explicit URL port, or 443 for {@code https} / 80 otherwise
     * @return resolved addresses
     * @throws UnknownHostException when resolution fails
     */
    protected InetAddress[] resolve(String hostname, int port) throws UnknownHostException {
        return resolve(hostname);
    }

    /**
     * Resolves a host name (the port-independent part of {@link #resolve(String, int)}); a null host resolves to the
     * loopback addresses. Overridable for tests.
     *
     * @param hostname host name or IP literal
     * @return resolved addresses
     * @throws UnknownHostException when resolution fails
     */
    protected InetAddress[] resolve(String hostname) throws UnknownHostException {
        return InetAddress.getAllByName(hostname);
    }

    /**
     * Python {@code _pinned_request}: describes a request to {@code url} sent to the pinned {@code address}, with the
     * original {@code Host} header and TLS SNI host name.
     *
     * @param url original URL
     * @param host host name used for SNI and certificate verification
     * @param address pinned IP address
     * @return {@code url} (the pinned URL), {@code host_header}, {@code sni_hostname}
     */
    public static Map<String, String> pinnedRequest(String url, String host, String address) {
        SplitUrl parts = SplitUrl.split(url, "");
        String ipHost = address.contains(":") ? "[" + address + "]" : address;
        Integer port = parts.port();
        String netloc = port == null ? ipHost : ipHost + ":" + port;
        Map<String, String> out = new LinkedHashMap<>();
        out.put("url", urlunsplit(parts.scheme, netloc, parts.path, parts.query, ""));
        out.put("host_header", parts.netloc);
        out.put("sni_hostname", host);
        return out;
    }

    // ------------------------------------------------------------------ card parsing

    /**
     * Python {@code _select_interface}: picks the first JSON-RPC interface with an HTTP(S) URL and a protocol
     * version. The legacy top-level {@code url}/{@code preferredTransport} pair is tried first.
     *
     * @param card Agent Card
     * @return {@code {url, protocol_binding: "JSONRPC", protocol_version}}
     * @throws A2ADiscoveryError {@code CARD_INVALID} when no compatible interface exists
     */
    @SuppressWarnings("unchecked")
    public static Map<String, String> selectInterface(Map<String, Object> card) {
        Object interfaces = card.get("supportedInterfaces");
        if (!(interfaces instanceof List)) {
            interfaces = card.get("additionalInterfaces");
        }
        List<Object> candidates = new ArrayList<>();
        if (card.get("url") instanceof String) {
            Map<String, Object> legacy = new LinkedHashMap<>();
            legacy.put("url", card.get("url"));
            legacy.put("protocolBinding", card.containsKey("preferredTransport")
                    ? card.get("preferredTransport") : "JSONRPC");
            legacy.put("protocolVersion", card.containsKey("protocolVersion") ? card.get("protocolVersion") : "");
            candidates.add(legacy);
        }
        if (interfaces instanceof List) {
            candidates.addAll((List<Object>) interfaces);
        }
        for (Object candidate : candidates) {
            if (!(candidate instanceof Map)) {
                continue;
            }
            Map<String, Object> item = (Map<String, Object>) candidate;
            String binding = pyStr(firstTruthy(item.get("protocolBinding"), item.get("transport"), ""));
            String url = pyStr(firstTruthy(item.get("url"), "")).strip();
            String protocolVersion = pyStr(firstTruthy(item.get("protocolVersion"), card.get("protocolVersion"), ""))
                    .strip();
            if ("JSONRPC".equals(binding.toUpperCase(Locale.ROOT)) && !url.isEmpty() && !protocolVersion.isEmpty()) {
                SplitUrl parsed = SplitUrl.split(url, "");
                if (("http".equals(parsed.scheme) || "https".equals(parsed.scheme)) && parsed.hostname() != null) {
                    Map<String, String> selected = new LinkedHashMap<>();
                    selected.put("url", url);
                    selected.put("protocol_binding", "JSONRPC");
                    selected.put("protocol_version", protocolVersion);
                    return selected;
                }
            }
        }
        throw new A2ADiscoveryError("CARD_INVALID", "Agent Card has no compatible JSON-RPC interface");
    }

    /**
     * Python {@code fetch_agent_card}: normalizes the URL, validates and pins the target, fetches and validates the
     * card, selects its JSON-RPC interface (whose URL must pass the same network policy) and fingerprints it.
     *
     * @param url discovery URL
     * @param cardPath optional card path
     * @param allowHttp allow plain HTTP at all
     * @param allowPrivateNetwork allow RFC 1918 targets
     * @param allowPublicHttp allow plain HTTP to public targets
     * @return the discovered card
     * @throws A2ADiscoveryError on any validation or fetch failure
     */
    public DiscoveredCard fetchAgentCard(String url, String cardPath, boolean allowHttp, boolean allowPrivateNetwork,
            boolean allowPublicHttp) {
        List<String> normalized = normalizeUrl(url, cardPath);
        String sourceUrl = normalized.get(0);
        String normalizedPath = normalized.get(1);
        String cardUrl = normalized.get(2);
        Map.Entry<String, String> target = validateTarget(cardUrl, allowHttp, allowPrivateNetwork, allowPublicHttp);
        byte[] content;
        try {
            content = pinnedGet(cardUrl, target.getKey(), target.getValue());
        } catch (IOException exc) {
            // Python catches httpx.HTTPError: transport, protocol, decoding and status errors alike.
            throw new A2ADiscoveryError("CARD_FETCH_FAILED", "Agent Card request failed", exc);
        }
        if (content.length > MAX_CARD_BYTES) {
            throw new A2ADiscoveryError("CARD_INVALID", "Agent Card is too large");
        }
        JsonNode parsed;
        try {
            parsed = CARD_JSON.readTree(content);
        } catch (IOException exc) {
            throw new A2ADiscoveryError("CARD_INVALID", "Agent Card is not valid JSON", exc);
        }
        if (parsed == null || parsed.isMissingNode()) {
            throw new A2ADiscoveryError("CARD_INVALID", "Agent Card is not valid JSON");
        }
        Object cardValue = toPython(parsed);
        if (!(cardValue instanceof Map)) {
            throw new A2ADiscoveryError("CARD_INVALID", "Agent Card must contain a name");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> canonical = (Map<String, Object>) cardValue;
        if (pyStr(firstTruthy(canonical.get("name"), "")).strip().isEmpty()) {
            throw new A2ADiscoveryError("CARD_INVALID", "Agent Card must contain a name");
        }
        Map<String, String> selected = selectInterface(canonical);
        validateTarget(selected.get("url"), allowHttp, allowPrivateNetwork, allowPublicHttp);
        String digest = sha256Hex(dumpsSorted(canonical).getBytes(StandardCharsets.US_ASCII));
        return new DiscoveredCard(sourceUrl, normalizedPath, cardUrl, "sha256:" + digest, canonical, selected);
    }

    // ------------------------------------------------------------------ candidates

    private static Instant asUtc(Object value) {
        if (value instanceof Instant) {
            return (Instant) value;
        }
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).toInstant();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toInstant();
        }
        if (value instanceof LocalDateTime) {
            return ((LocalDateTime) value).toInstant(ZoneOffset.UTC);
        }
        if (value instanceof java.util.Date) {
            return ((java.util.Date) value).toInstant();
        }
        if (value instanceof CharSequence) {
            String text = value.toString().strip().replace(' ', 'T');
            if (text.endsWith("Z") || text.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                return OffsetDateTime.parse(text).toInstant();
            }
            return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
        }
        throw new IllegalStateException("expires_at is not a datetime: " + value);
    }

    private static Map<String, Object> cardPayload(DiscoveredCard card) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source_url", card.sourceUrl());
        payload.put("card_path", card.cardPath());
        payload.put("card_url", card.cardUrl());
        payload.put("card_fingerprint", card.cardFingerprint());
        payload.put("agent_card", card.agentCard());
        payload.put("selected_interface", card.selectedInterface());
        return payload;
    }

    @SuppressWarnings("unchecked")
    private static DiscoveredCard cardFromPayload(Map<String, Object> payload) {
        Map<String, String> selected = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : ((Map<String, Object>) required(payload, "selected_interface"))
                .entrySet()) {
            selected.put(entry.getKey(), entry.getValue() == null ? null : pyStr(entry.getValue()));
        }
        return new DiscoveredCard(
                pyStr(required(payload, "source_url")),
                pyStr(required(payload, "card_path")),
                pyStr(required(payload, "card_url")),
                pyStr(required(payload, "card_fingerprint")),
                new LinkedHashMap<>((Map<String, Object>) required(payload, "agent_card")),
                selected);
    }

    private static Object required(Map<String, Object> payload, String key) {
        if (!payload.containsKey(key)) {
            throw new IllegalStateException("discovery payload is missing key: " + key);
        }
        return payload.get(key);
    }

    /**
     * Python {@code create_candidate}: fetches the card with the current discovery settings and stores it as a
     * pending candidate for {@value #DISCOVERY_TTL_SECONDS} seconds (expired candidates among the oldest
     * {@value #MAX_DISCOVERY_CANDIDATES} + 1 are purged first; at most {@value #MAX_DISCOVERY_CANDIDATES} may be
     * pending).
     *
     * @param url discovery URL
     * @param cardPath optional card path
     * @return {@code {discovery_id, expires_at, source_url, card_path, card_url, card_fingerprint, agent_card,
     *     selected_interface}}
     * @throws A2ADiscoveryError on any discovery failure or {@code DISCOVERY_LIMIT_REACHED}
     */
    public Map<String, Object> createCandidate(String url, String cardPath) {
        return createCandidate(handler, url, cardPath);
    }

    /**
     * Python {@code create_candidate(handler, url, card_path)} with an explicit handler.
     *
     * @param handler database handler
     * @param url discovery URL
     * @param cardPath optional card path
     * @return the candidate (see {@link #createCandidate(String, String)})
     */
    public Map<String, Object> createCandidate(DbHandler handler, String url, String cardPath) {
        A2ADiscoverySettingsBody settings = settingsService.get();
        DiscoveredCard card = fetchAgentCard(url, cardPath, settings.allowHttp(), settings.allowPrivateNetwork(),
                settings.allowPublicHttp());
        OffsetDateTime now = Utils.utcNow(clock);
        List<Map<String, Object>> rows = handler.listRecords(DISCOVERY_TABLE, Map.of(),
                MAX_DISCOVERY_CANDIDATES + 1, 0, List.of(Map.entry("created_at", Boolean.FALSE)));
        for (Map<String, Object> row : rows) {
            if (!asUtc(row.get("expires_at")).isAfter(now.toInstant())) {
                handler.delete(DISCOVERY_TABLE, Map.of("discovery_id", row.get("discovery_id")));
            }
        }
        long remaining = handler.countRecords(DISCOVERY_TABLE, Map.of());
        if (remaining >= MAX_DISCOVERY_CANDIDATES) {
            throw new A2ADiscoveryError("DISCOVERY_LIMIT_REACHED", "too many pending discoveries");
        }
        String discoveryId = "disc_" + UUID.randomUUID().toString().replace("-", "");
        OffsetDateTime expiresAt = now.plusSeconds(DISCOVERY_TTL_SECONDS);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("discovery_id", discoveryId);
        values.put("payload", cardPayload(card));
        values.put("expires_at", expiresAt);
        values.put("created_at", now);
        handler.create(DISCOVERY_TABLE, values);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("discovery_id", discoveryId);
        out.put("expires_at", Utils.isoDatetime(expiresAt));
        out.put("source_url", card.sourceUrl());
        out.put("card_path", card.cardPath());
        out.put("card_url", card.cardUrl());
        out.put("card_fingerprint", card.cardFingerprint());
        out.put("agent_card", card.agentCard());
        out.put("selected_interface", card.selectedInterface());
        return out;
    }

    /**
     * Python {@code get_candidate}: loads a pending candidate; expired ones are deleted.
     *
     * @param discoveryId discovery id
     * @return the stored card
     * @throws A2ADiscoveryError {@code DISCOVERY_NOT_FOUND} when unknown or expired
     */
    public DiscoveredCard getCandidate(String discoveryId) {
        return getCandidate(handler, discoveryId);
    }

    /**
     * Python {@code get_candidate(handler, discovery_id)} with an explicit handler.
     *
     * @param handler database handler
     * @param discoveryId discovery id
     * @return the stored card
     * @throws A2ADiscoveryError {@code DISCOVERY_NOT_FOUND} when unknown or expired
     */
    @SuppressWarnings("unchecked")
    public DiscoveredCard getCandidate(DbHandler handler, String discoveryId) {
        Optional<Map<String, Object>> found = handler.get(DISCOVERY_TABLE, Map.of("discovery_id", discoveryId));
        if (found.isEmpty() || !asUtc(found.get().get("expires_at")).isAfter(Utils.utcNow(clock).toInstant())) {
            if (found.isPresent()) {
                handler.delete(DISCOVERY_TABLE, Map.of("discovery_id", discoveryId));
            }
            throw new A2ADiscoveryError("DISCOVERY_NOT_FOUND", "discovery candidate not found or expired");
        }
        Object payload = found.get().get("payload");
        if (payload instanceof String) {
            payload = JsonColumnCodec.loads((String) payload);
        }
        return cardFromPayload((Map<String, Object>) payload);
    }

    /**
     * Python {@code delete_candidate}.
     *
     * @param discoveryId discovery id
     */
    public void deleteCandidate(String discoveryId) {
        deleteCandidate(handler, discoveryId);
    }

    /**
     * Python {@code delete_candidate(handler, discovery_id)} with an explicit handler.
     *
     * @param handler database handler
     * @param discoveryId discovery id
     */
    public void deleteCandidate(DbHandler handler, String discoveryId) {
        handler.delete(DISCOVERY_TABLE, Map.of("discovery_id", discoveryId));
    }

    /**
     * Python {@code critical_identity}: the security-relevant identity of a card and its selected interface; a change
     * of any element requires re-confirmation.
     *
     * @param card Agent Card
     * @param selected selected interface
     * @return {@code (url, binding, securityRequirements, sorted scheme names, provider url, signature protected
     *     headers)}
     */
    @SuppressWarnings("unchecked")
    public static List<Object> criticalIdentity(Map<String, ?> card, Map<String, ?> selected) {
        Object schemes = card.get("securitySchemes");
        List<String> schemeNames = new ArrayList<>();
        if (schemes instanceof Map) {
            for (Object key : ((Map<Object, Object>) schemes).keySet()) {
                schemeNames.add(String.valueOf(key));
            }
            schemeNames.sort(A2aDiscovery::compareCodePoints);
        }
        Object provider = card.get("provider");
        Object securityRequirements = card.get("securityRequirements");
        List<Object> protectedHeaders = new ArrayList<>();
        Object signatures = card.get("signatures");
        if (signatures instanceof List && AgentTemplate.isTruthy(signatures)) {
            for (Object item : (List<Object>) signatures) {
                if (item instanceof Map) {
                    protectedHeaders.add(((Map<String, Object>) item).get("protected"));
                }
            }
        }
        List<Object> identity = new ArrayList<>();
        identity.add(selected.get("url"));
        identity.add(pyStr(firstTruthy(selected.get("protocol_binding"), "")).toUpperCase(Locale.ROOT));
        identity.add(AgentTemplate.isTruthy(securityRequirements) ? securityRequirements : new ArrayList<>());
        identity.add(schemeNames);
        identity.add(provider instanceof Map ? ((Map<String, Object>) provider).get("url") : null);
        identity.add(protectedHeaders);
        return identity;
    }

    // ------------------------------------------------------------------ pinned HTTP GET

    /**
     * Sends {@code GET url} to the pinned address (httpx with {@code follow_redirects=False, timeout=10,
     * trust_env=False}) and returns the decoded body of a 2xx response. Overridable for tests.
     *
     * @param url card URL
     * @param host host name used for SNI and certificate verification
     * @param address pinned IP address
     * @return decoded response body
     * @throws IOException on transport errors and non-2xx statuses
     */
    protected byte[] pinnedGet(String url, String host, String address) throws IOException {
        Map<String, String> pinned = pinnedRequest(url, host, address);
        SplitUrl parts = SplitUrl.split(url, "");
        boolean https = "https".equals(parts.scheme);
        Integer explicitPort = parts.port();
        int port = explicitPort != null ? explicitPort : (https ? 443 : 80);
        String target = (parts.path.isEmpty() ? "/" : parts.path) + (parts.query.isEmpty() ? "" : "?" + parts.query);
        InetAddress ip = InetAddress.getByName(address);
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(ip, port), HTTP_TIMEOUT_MS);
            raw.setSoTimeout(HTTP_TIMEOUT_MS);
            Socket socket = raw;
            if (https) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                // The peer host drives SNI and certificate host name verification (httpx "sni_hostname").
                SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
                // TLS 1.2+ and host name verification against the original host (httpx default verify context).
                SSLParameters params = LinkMtlsClientContext.clientParameters();
                if (!host.contains(":") && !IPV4_LITERAL.matcher(host).matches()) {
                    params.setServerNames(List.of(new SNIHostName(host)));
                }
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(HTTP_TIMEOUT_MS);
                ssl.startHandshake();
                socket = ssl;
            }
            try (Socket active = socket) {
                OutputStream out = active.getOutputStream();
                String request = "GET " + target + " HTTP/1.1\r\n"
                        + "Host: " + pinned.get("host_header") + "\r\n"
                        + "Accept: application/json\r\n"
                        + "Accept-Encoding: gzip, deflate\r\n"
                        + "Connection: close\r\n"
                        + "User-Agent: openjiuwen-manager-server\r\n"
                        + "\r\n";
                out.write(request.getBytes(StandardCharsets.UTF_8));
                out.flush();
                return readResponse(new java.io.BufferedInputStream(active.getInputStream()));
            }
        }
    }

    private static byte[] readResponse(InputStream in) throws IOException {
        int status;
        Map<String, String> headers;
        do {
            String statusLine = readLine(in);
            String[] fields = statusLine.split(" ", 3);
            if (fields.length < 2 || !fields[0].startsWith("HTTP/")) {
                throw new IOException("invalid HTTP status line");
            }
            try {
                status = Integer.parseInt(fields[1].strip());
            } catch (NumberFormatException exc) {
                throw new IOException("invalid HTTP status code", exc);
            }
            headers = readHeaders(in);
        } while (status >= 100 && status < 200);
        if (status < 200 || status >= 300) {
            // httpx raise_for_status(): anything but 2xx (redirects are not followed).
            throw new IOException("HTTP status " + status);
        }
        byte[] rawBody;
        String transferEncoding = headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT);
        if (status == 204) {
            rawBody = new byte[0];
        } else if (transferEncoding.contains("chunked")) {
            rawBody = readChunked(in);
        } else if (headers.containsKey("content-length")) {
            long length;
            try {
                length = Long.parseLong(headers.get("content-length").strip());
            } catch (NumberFormatException exc) {
                throw new IOException("invalid Content-Length", exc);
            }
            rawBody = readFixed(in, length);
        } else {
            rawBody = readCapped(in, MAX_CARD_BYTES + 1L);
        }
        return decodeContent(rawBody, headers.getOrDefault("content-encoding", ""));
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int current = in.read();
            if (current < 0) {
                throw new IOException("connection closed while reading headers");
            }
            if (current == '\n') {
                byte[] bytes = line.toByteArray();
                int length = previous == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
            }
            line.write(current);
            if (line.size() > MAX_HEADER_LINE) {
                throw new IOException("HTTP header line too long");
            }
            previous = current;
        }
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        for (int count = 0; ; count++) {
            if (count > MAX_HEADER_COUNT) {
                throw new IOException("too many HTTP headers");
            }
            String line = readLine(in);
            if (line.isEmpty()) {
                return headers;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IOException("invalid HTTP header");
            }
            String name = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            headers.merge(name, value, (left, right) -> left + ", " + right);
        }
    }

    private static byte[] readFixed(InputStream in, long length) throws IOException {
        if (length > MAX_CARD_BYTES) {
            // The decoded body can only be larger; reading it fully would not change the outcome.
            return readCapped(in, MAX_CARD_BYTES + 1L);
        }
        byte[] body = in.readNBytes((int) length);
        if (body.length < length) {
            throw new IOException("connection closed before the full body was read");
        }
        return body;
    }

    private static byte[] readCapped(InputStream in, long cap) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (body.size() < cap) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, cap - body.size()));
            if (read < 0) {
                break;
            }
            body.write(buffer, 0, read);
        }
        return body.toByteArray();
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            int semicolon = sizeLine.indexOf(';');
            String sizeText = (semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).strip();
            long size;
            try {
                size = Long.parseLong(sizeText, 16);
            } catch (NumberFormatException exc) {
                throw new IOException("invalid chunk size", exc);
            }
            if (size == 0) {
                readHeaders(in);
                return body.toByteArray();
            }
            if (body.size() + size > MAX_CARD_BYTES + 1L) {
                body.write(readCapped(in, MAX_CARD_BYTES + 1L - body.size()));
                return body.toByteArray();
            }
            byte[] chunk = in.readNBytes((int) size);
            if (chunk.length < size) {
                throw new IOException("connection closed inside a chunk");
            }
            body.write(chunk);
            readLine(in);
        }
    }

    private static byte[] decodeContent(byte[] raw, String contentEncoding) throws IOException {
        byte[] data = raw;
        String[] encodings = contentEncoding.split(",");
        for (int i = encodings.length - 1; i >= 0; i--) {
            String encoding = encodings[i].strip().toLowerCase(Locale.ROOT);
            if ("gzip".equals(encoding) || "x-gzip".equals(encoding)) {
                try (InputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
                    data = readCapped(gzip, MAX_CARD_BYTES + 1L);
                }
            } else if ("deflate".equals(encoding)) {
                data = inflate(data);
            }
            // Unsupported encodings are passed through unchanged, as httpx does.
        }
        return data;
    }

    private static byte[] inflate(byte[] data) throws IOException {
        try {
            return inflate(data, false);
        } catch (DataFormatException exc) {
            try {
                return inflate(data, true);
            } catch (DataFormatException rawExc) {
                throw new IOException("invalid deflate content", rawExc);
            }
        }
    }

    private static byte[] inflate(byte[] data, boolean nowrap) throws DataFormatException {
        Inflater inflater = new Inflater(nowrap);
        try {
            inflater.setInput(data);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            while (!inflater.finished() && out.size() <= MAX_CARD_BYTES) {
                int count = inflater.inflate(buffer);
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break;
                }
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    // ------------------------------------------------------------------ address helpers

    private static boolean inPrivateNetworks(InetAddress address) {
        for (Cidr network : PRIVATE_NETWORKS) {
            if (network.contains(address)) {
                return true;
            }
        }
        return false;
    }

    /**
     * CPython {@code ipaddress} {@code is_global}.
     *
     * @param address address
     * @return whether the address is globally reachable
     */
    static boolean isGlobal(InetAddress address) {
        if (address instanceof Inet4Address) {
            return !IPV4_SHARED.contains(address) && !isPrivate(address, IPV4_NOT_GLOBAL, IPV4_PRIVATE_EXCEPTIONS);
        }
        return !isPrivate(address, IPV6_PRIVATE, IPV6_PRIVATE_EXCEPTIONS);
    }

    private static boolean isPrivate(InetAddress address, List<Cidr> networks, List<Cidr> exceptions) {
        boolean inNetworks = networks.stream().anyMatch(network -> network.contains(address));
        return inNetworks && exceptions.stream().noneMatch(network -> network.contains(address));
    }

    /**
     * Formats an address like {@code getaddrinfo}/{@code inet_ntop}: dotted IPv4, RFC 5952 compressed lower-case
     * IPv6 without the scope id.
     *
     * @param address address
     * @return textual address
     */
    static String formatAddress(InetAddress address) {
        if (address instanceof Inet4Address) {
            return address.getHostAddress();
        }
        byte[] bytes = address.getAddress();
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((bytes[2 * i] & 0xff) << 8) | (bytes[2 * i + 1] & 0xff);
        }
        int bestStart = -1;
        int bestLength = 0;
        for (int i = 0; i < 8; ) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && groups[j] == 0) {
                j++;
            }
            if (j - i > bestLength) {
                bestStart = i;
                bestLength = j - i;
            }
            i = j;
        }
        if (bestLength < 2) {
            bestStart = -1;
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                text.append("::");
                i += bestLength - 1;
                continue;
            }
            if (text.length() > 0 && text.charAt(text.length() - 1) != ':') {
                text.append(':');
            }
            text.append(Integer.toHexString(groups[i]));
        }
        return text.toString();
    }

    /** An IPv4 or IPv6 network. */
    private static final class Cidr {
        private final byte[] network;
        private final int prefix;

        private Cidr(byte[] network, int prefix) {
            this.network = network;
            this.prefix = prefix;
        }

        static Cidr parse(String cidr) {
            int slash = cidr.indexOf('/');
            try {
                byte[] address = InetAddress.getByName(cidr.substring(0, slash)).getAddress();
                if (cidr.startsWith("::ffff:0:0")) {
                    // getByName folds the IPv4-mapped prefix into an IPv4 address; keep the 16-byte form.
                    address = new byte[16];
                    address[10] = (byte) 0xff;
                    address[11] = (byte) 0xff;
                }
                return new Cidr(address, Integer.parseInt(cidr.substring(slash + 1)));
            } catch (UnknownHostException exc) {
                throw new IllegalStateException("invalid network literal: " + cidr, exc);
            }
        }

        boolean contains(InetAddress address) {
            byte[] bytes = address.getAddress();
            if (bytes.length != network.length) {
                return false;
            }
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (bytes[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xff << (8 - rest)) & 0xff;
            return (bytes[full] & mask) == (network[full] & mask);
        }
    }

    // ------------------------------------------------------------------ urllib.parse equivalents

    /** CPython {@code urllib.parse.urlsplit} result with the {@code hostname}/{@code port}/user info accessors. */
    private static final class SplitUrl {
        private final String scheme;
        private final String netloc;
        private final String path;
        private final String query;
        private final String fragment;

        private SplitUrl(String scheme, String netloc, String path, String query, String fragment) {
            this.scheme = scheme;
            this.netloc = netloc;
            this.path = path;
            this.query = query;
            this.fragment = fragment;
        }

        static SplitUrl split(String input, String defaultScheme) {
            String url = input == null ? "" : input;
            int start = 0;
            while (start < url.length() && url.charAt(start) <= ' ') {
                start++;
            }
            url = url.substring(start).replace("\t", "").replace("\r", "").replace("\n", "");
            String scheme = defaultScheme;
            String netloc = "";
            String query = "";
            String fragment = "";
            int colon = url.indexOf(':');
            if (colon > 0 && url.charAt(0) < 128 && Character.isLetter(url.charAt(0))) {
                boolean valid = true;
                for (int i = 0; i < colon; i++) {
                    if (SCHEME_CHARS.indexOf(url.charAt(i)) < 0) {
                        valid = false;
                        break;
                    }
                }
                if (valid) {
                    scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
                    url = url.substring(colon + 1);
                }
            }
            if (url.startsWith("//")) {
                int delim = url.length();
                for (char c : new char[] {'/', '?', '#'}) {
                    int at = url.indexOf(c, 2);
                    if (at >= 0) {
                        delim = Math.min(delim, at);
                    }
                }
                netloc = url.substring(2, delim);
                url = url.substring(delim);
                boolean open = netloc.contains("[");
                boolean close = netloc.contains("]");
                if (open != close) {
                    throw new IllegalArgumentException("Invalid IPv6 URL");
                }
                if (open) {
                    String afterOpen = netloc.substring(netloc.indexOf('[') + 1);
                    int closeAt = afterOpen.indexOf(']');
                    checkBracketedHost(closeAt >= 0 ? afterOpen.substring(0, closeAt) : afterOpen);
                }
            }
            int hash = url.indexOf('#');
            if (hash >= 0) {
                fragment = url.substring(hash + 1);
                url = url.substring(0, hash);
            }
            int question = url.indexOf('?');
            if (question >= 0) {
                query = url.substring(question + 1);
                url = url.substring(0, question);
            }
            return new SplitUrl(scheme, netloc, url, query, fragment);
        }

        private static void checkBracketedHost(String hostname) {
            if (hostname.startsWith("v")) {
                if (!IPV_FUTURE.matcher(hostname).matches()) {
                    throw new IllegalArgumentException("IPvFuture address is invalid");
                }
                return;
            }
            if (!hostname.contains(":") || !IPV6_LITERAL_CHARS.matcher(hostname).matches()) {
                throw new IllegalArgumentException("'" + hostname + "' does not appear to be an IPv4 or IPv6 address");
            }
            try {
                InetAddress.getByName(hostname);
            } catch (UnknownHostException exc) {
                throw new IllegalArgumentException(
                        "'" + hostname + "' does not appear to be an IPv4 or IPv6 address", exc);
            }
        }

        private String hostinfo() {
            int at = netloc.lastIndexOf('@');
            return at >= 0 ? netloc.substring(at + 1) : netloc;
        }

        private String[] hostAndPort() {
            String hostinfo = hostinfo();
            int open = hostinfo.indexOf('[');
            String host;
            String port;
            if (open >= 0) {
                String bracketed = hostinfo.substring(open + 1);
                int close = bracketed.indexOf(']');
                host = close >= 0 ? bracketed.substring(0, close) : bracketed;
                String afterHost = close >= 0 ? bracketed.substring(close + 1) : "";
                int colon = afterHost.indexOf(':');
                port = colon >= 0 ? afterHost.substring(colon + 1) : "";
            } else {
                int colon = hostinfo.indexOf(':');
                host = colon >= 0 ? hostinfo.substring(0, colon) : hostinfo;
                port = colon >= 0 ? hostinfo.substring(colon + 1) : "";
            }
            return new String[] {host, port};
        }

        String hostname() {
            String host = hostAndPort()[0];
            if (host.isEmpty()) {
                return null;
            }
            int percent = host.indexOf('%');
            if (percent >= 0) {
                return host.substring(0, percent).toLowerCase(Locale.ROOT) + host.substring(percent);
            }
            return host.toLowerCase(Locale.ROOT);
        }

        Integer port() {
            String port = hostAndPort()[1];
            if (port.isEmpty()) {
                return null;
            }
            for (int i = 0; i < port.length(); i++) {
                char c = port.charAt(i);
                if (c < '0' || c > '9') {
                    throw new IllegalArgumentException("Port could not be cast to integer value as '" + port + "'");
                }
            }
            BigInteger value = new BigInteger(port);
            if (value.compareTo(BigInteger.valueOf(65_535)) > 0) {
                throw new IllegalArgumentException("Port out of range 0-65535");
            }
            return value.intValue();
        }

        String username() {
            int at = netloc.lastIndexOf('@');
            if (at < 0) {
                return null;
            }
            String userinfo = netloc.substring(0, at);
            int colon = userinfo.indexOf(':');
            return colon >= 0 ? userinfo.substring(0, colon) : userinfo;
        }

        String password() {
            int at = netloc.lastIndexOf('@');
            if (at < 0) {
                return null;
            }
            String userinfo = netloc.substring(0, at);
            int colon = userinfo.indexOf(':');
            return colon >= 0 ? userinfo.substring(colon + 1) : null;
        }
    }

    /** CPython {@code urlunsplit} for schemes that use a netloc. */
    private static String urlunsplit(String scheme, String netloc, String path, String query, String fragment) {
        String url = path;
        if (!netloc.isEmpty() || (!scheme.isEmpty() && !url.startsWith("//"))) {
            if (!url.isEmpty() && !url.startsWith("/")) {
                url = "/" + url;
            }
            url = "//" + netloc + url;
        }
        if (!scheme.isEmpty()) {
            url = scheme + ":" + url;
        }
        if (!query.isEmpty()) {
            url = url + "?" + query;
        }
        if (!fragment.isEmpty()) {
            url = url + "#" + fragment;
        }
        return url;
    }

    /** CPython {@code urljoin} for an http(s) base with a path ending in a slash. */
    private static String urljoin(String base, String url) {
        if (url.isEmpty()) {
            return base;
        }
        SplitUrl baseParts = SplitUrl.split(base, "");
        SplitUrl parts = SplitUrl.split(url, baseParts.scheme);
        if (!parts.scheme.equals(baseParts.scheme)) {
            return url;
        }
        if (!parts.netloc.isEmpty()) {
            return urlunsplit(parts.scheme, parts.netloc, parts.path, parts.query, parts.fragment);
        }
        String netloc = baseParts.netloc;
        if (parts.path.isEmpty()) {
            String query = parts.query.isEmpty() ? baseParts.query : parts.query;
            return urlunsplit(parts.scheme, netloc, baseParts.path, query, parts.fragment);
        }
        List<String> baseSegments = new ArrayList<>(List.of(baseParts.path.split("/", -1)));
        if (!baseSegments.get(baseSegments.size() - 1).isEmpty()) {
            baseSegments.remove(baseSegments.size() - 1);
        }
        List<String> segments;
        if (parts.path.startsWith("/")) {
            segments = new ArrayList<>(List.of(parts.path.split("/", -1)));
        } else {
            segments = new ArrayList<>(baseSegments);
            segments.addAll(List.of(parts.path.split("/", -1)));
            // Filter out elements that would cause redundant slashes on re-joining the resolved path.
            if (segments.size() > 2) {
                List<String> middle = new ArrayList<>();
                for (String segment : segments.subList(1, segments.size() - 1)) {
                    if (!segment.isEmpty()) {
                        middle.add(segment);
                    }
                }
                List<String> filtered = new ArrayList<>();
                filtered.add(segments.get(0));
                filtered.addAll(middle);
                filtered.add(segments.get(segments.size() - 1));
                segments = filtered;
            }
        }
        String resolved = resolveSegments(segments);
        return urlunsplit(parts.scheme, netloc, resolved.isEmpty() ? "/" : resolved, parts.query, parts.fragment);
    }

    private static String resolveSegments(List<String> segments) {
        List<String> resolved = new ArrayList<>();
        for (String segment : segments) {
            if ("..".equals(segment)) {
                if (!resolved.isEmpty()) {
                    resolved.remove(resolved.size() - 1);
                }
            } else if (!".".equals(segment)) {
                resolved.add(segment);
            }
        }
        String last = segments.get(segments.size() - 1);
        if (".".equals(last) || "..".equals(last)) {
            resolved.add("");
        }
        return String.join("/", resolved);
    }

    /** CPython {@code urllib.parse.unquote} (UTF-8, errors replaced). */
    static String unquote(String text) {
        if (text.indexOf('%') < 0) {
            return text;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length()
                    && Character.digit(text.charAt(i + 1), 16) >= 0 && Character.digit(text.charAt(i + 2), 16) >= 0) {
                bytes.write(Character.digit(text.charAt(i + 1), 16) * 16 + Character.digit(text.charAt(i + 2), 16));
                i += 3;
                continue;
            }
            int codePoint = text.codePointAt(i);
            byte[] encoded = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8);
            bytes.write(encoded, 0, encoded.length);
            i += Character.charCount(codePoint);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException exc) {
            throw new IllegalStateException("UTF-8 decoding with replacement cannot fail", exc);
        }
    }

    private static String rstrip(String text, char c) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == c) {
            end--;
        }
        return text.substring(0, end);
    }

    private static String lstrip(String text, char c) {
        int start = 0;
        while (start < text.length() && text.charAt(start) == c) {
            start++;
        }
        return text.substring(start);
    }

    private static boolean isNonEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    // ------------------------------------------------------------------ Python value helpers

    private static Object firstTruthy(Object... values) {
        for (int i = 0; i < values.length - 1; i++) {
            if (AgentTemplate.isTruthy(values[i])) {
                return values[i];
            }
        }
        return values[values.length - 1];
    }

    /**
     * Python {@code str(value)} for JSON-like values.
     *
     * @param value value
     * @return Python string form
     */
    @SuppressWarnings("unchecked")
    static String pyStr(Object value) {
        if (value instanceof String) {
            return (String) value;
        }
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d)) {
                return "nan";
            }
            if (Double.isInfinite(d)) {
                return d > 0 ? "inf" : "-inf";
            }
            return pyFloatRepr(d);
        }
        if (value instanceof Number) {
            return value.toString();
        }
        if (value instanceof List) {
            List<String> items = new ArrayList<>();
            for (Object item : (List<Object>) value) {
                items.add(pyRepr(item));
            }
            return "[" + String.join(", ", items) + "]";
        }
        if (value instanceof Map) {
            List<String> items = new ArrayList<>();
            for (Map.Entry<Object, Object> entry : ((Map<Object, Object>) value).entrySet()) {
                items.add(pyRepr(entry.getKey()) + ": " + pyRepr(entry.getValue()));
            }
            return "{" + String.join(", ", items) + "}";
        }
        return String.valueOf(value);
    }

    private static String pyRepr(Object value) {
        if (value instanceof String) {
            String text = (String) value;
            char quote = text.contains("'") && !text.contains("\"") ? '"' : '\'';
            StringBuilder out = new StringBuilder().append(quote);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\\' || c == quote) {
                    out.append('\\').append(c);
                } else if (c == '\n') {
                    out.append("\\n");
                } else if (c == '\r') {
                    out.append("\\r");
                } else if (c == '\t') {
                    out.append("\\t");
                } else if (c < 0x20 || c == 0x7f) {
                    out.append(String.format("\\x%02x", (int) c));
                } else {
                    out.append(c);
                }
            }
            return out.append(quote).toString();
        }
        return pyStr(value);
    }

    /**
     * CPython {@code float.__repr__}: shortest round-trip digits, exponent form outside {@code 1e-4 <= |x| < 1e16}.
     *
     * @param value finite double
     * @return repr text
     */
    static String pyFloatRepr(double value) {
        if (value == 0.0) {
            return 1.0 / value < 0 ? "-0.0" : "0.0";
        }
        String sign = value < 0 ? "-" : "";
        BigDecimal decimal = new BigDecimal(Double.toString(Math.abs(value))).stripTrailingZeros();
        String digits = decimal.unscaledValue().toString();
        int exponent = digits.length() - 1 - decimal.scale();
        if (exponent >= -4 && exponent < 16) {
            String plain = decimal.toPlainString();
            return sign + (plain.contains(".") ? plain : plain + ".0");
        }
        String mantissa = digits.length() > 1 ? digits.charAt(0) + "." + digits.substring(1) : digits;
        String exponentText = String.format("%02d", Math.abs(exponent));
        return sign + mantissa + "e" + (exponent < 0 ? "-" : "+") + exponentText;
    }

    /** Converts parsed JSON into Java values with object keys sorted recursively (Python canonical round trip). */
    private static Object toPython(JsonNode node) {
        if (node.isObject()) {
            List<String> keys = new ArrayList<>();
            Iterator<String> names = node.fieldNames();
            while (names.hasNext()) {
                keys.add(names.next());
            }
            keys.sort(A2aDiscovery::compareCodePoints);
            Map<String, Object> out = new LinkedHashMap<>();
            for (String key : keys) {
                out.put(key, toPython(node.get(key)));
            }
            return out;
        }
        if (node.isArray()) {
            List<Object> out = new ArrayList<>();
            for (JsonNode item : node) {
                out.add(toPython(item));
            }
            return out;
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            BigInteger value = node.bigIntegerValue();
            if (value.bitLength() < 32) {
                return value.intValue();
            }
            if (value.bitLength() < 64) {
                return value.longValue();
            }
            return value;
        }
        if (node.isNumber()) {
            return node.doubleValue();
        }
        return node.asText();
    }

    private static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    /**
     * CPython {@code json.dumps(value, sort_keys=True, separators=(",", ":"))} with the default
     * {@code ensure_ascii=True} and {@code allow_nan=True}.
     *
     * @param value JSON-like value
     * @return canonical JSON text (ASCII only)
     */
    @SuppressWarnings("unchecked")
    static String dumpsSorted(Object value) {
        StringBuilder out = new StringBuilder();
        writeJson(out, value);
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeJson(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String) {
            writeString(out, (String) value);
        } else if (value instanceof Boolean) {
            out.append((Boolean) value ? "true" : "false");
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d)) {
                out.append("NaN");
            } else if (Double.isInfinite(d)) {
                out.append(d > 0 ? "Infinity" : "-Infinity");
            } else {
                out.append(pyFloatRepr(d));
            }
        } else if (value instanceof BigDecimal) {
            out.append(pyFloatRepr(((BigDecimal) value).doubleValue()));
        } else if (value instanceof Number) {
            out.append(value.toString());
        } else if (value instanceof Map) {
            List<Map.Entry<Object, Object>> entries = new ArrayList<>(((Map<Object, Object>) value).entrySet());
            entries.sort((a, b) -> compareCodePoints(String.valueOf(a.getKey()), String.valueOf(b.getKey())));
            out.append('{');
            boolean first = true;
            for (Map.Entry<Object, Object> entry : entries) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(out, String.valueOf(entry.getKey()));
                out.append(':');
                writeJson(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Collection) {
            out.append('[');
            boolean first = true;
            for (Object item : (Collection<Object>) value) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeJson(out, item);
            }
            out.append(']');
        } else {
            writeString(out, String.valueOf(value));
        }
    }

    private static void writeString(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (c < 0x20 || c > 0x7e) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }
}
