/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubClient;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubPackageDownloader;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * Downloads packages. Every address, also that of a redirect, must match the policy, and nothing larger than the policy
 * allows is written.
 *
 * @since 2026-12-28
 */
public final class ArtifactDownloads {

    private static final Logger LOG = LoggerFactory.getLogger(ArtifactDownloads.class);
    private static final int MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Downloads one package.
     *
     * @param url address of the package
     * @param headers request headers, sent to the host of {@code url} only and not to the target of a redirect
     * @param sha256 expected checksum in hexadecimal, null or empty when unknown
     * @param policy what is allowed
     * @param directory existing directory the file is created in
     * @return the file
     * @throws HubFailure when the download fails or is refused; no file is left then
     */
    public Path download(String url, Map<String, String> headers, String sha256, Policy policy, Path directory) {
        MessageDigest digest = sha256();
        Path file = null;
        boolean isComplete = false;
        try {
            file = Files.createTempFile(directory, "package-", ".zip");
            try (OutputStream sink = new DigestOutputStream(Files.newOutputStream(file), digest)) {
                fetch(url, headers, policy, sink);
            }
            String expected = sha256 == null ? "" : sha256.strip();
            if (!expected.isEmpty() && !expected.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()))) {
                throw new HubFailure(HubFailure.CHECKSUM_MISMATCH, "下载文件校验失败（SHA256 不匹配）", 0, null);
            }
            isComplete = true;
            return file;
        } catch (IOException error) {
            throw new HubFailure(HubFailure.UNAVAILABLE,
                    "下载文件无法写入（" + error.getClass().getSimpleName() + "）", 0, error);
        } finally {
            if (!isComplete) {
                delete(file);
            }
        }
    }

    /**
     * Reads one JSON document under the rules of a download.
     *
     * @param url address
     * @param headers request headers
     * @param policy what is allowed
     * @return the document: a {@code Map}, a {@code List} or a value
     * @throws HubFailure when the request fails, is refused or the answer is not JSON
     */
    public Object json(String url, Map<String, String> headers, Policy policy) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        fetch(url, headers, policy, body);
        try {
            return JSON.readValue(body.toByteArray(), Object.class);
        } catch (IOException error) {
            // The exception quotes the answer, so it is not kept as the cause.
            throw new HubFailure(HubFailure.MALFORMED, "响应不是合法 JSON", 0, null);
        }
    }

    /**
     * Unpacks a connector package. Refuses entries that leave the directory and symbolic links.
     *
     * @param archive zip file
     * @param directory empty directory
     * @throws HubFailure when the archive is malformed or exceeds a limit
     */
    public static void unpack(Path archive, Path directory) {
        PackageUnpacker.unpack(archive, directory);
    }

    private static void fetch(String url, Map<String, String> headers, Policy policy, OutputStream sink) {
        long deadline = BoundedHttp.deadline(policy.timeout());
        URI address = BoundedHttp.address(url);
        Map<String, String> sent = headers == null ? Map.of() : headers;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            checkAllowed(address, policy);
            BoundedHttp.Reply reply = send(new BoundedHttp.Request(address, sent, policy.isTlsVerified(), deadline),
                    sink, policy.maxBytes());
            if (reply.isTooLarge()) {
                throw new HubFailure(HubFailure.TOO_LARGE, "下载内容大小超过限制", reply.status(), null);
            }
            if (reply.isSuccess()) {
                return;
            }
            if (!REDIRECTS.contains(reply.status())) {
                throw refusal(reply, sent);
            }
            address = redirect(address, reply.headers().firstValue("Location").orElse(""));
            // The headers may hold a credential, and they were meant for the first address only.
            sent = Map.of();
        }
        throw new HubFailure(HubFailure.REJECTED, "下载重定向次数超过限制", 0, null);
    }

    private static BoundedHttp.Reply send(BoundedHttp.Request request, OutputStream sink, long maxBytes) {
        String host = request.address().getHost();
        try {
            return BoundedHttp.get(request, sink, maxBytes);
        } catch (TimeoutException error) {
            throw new HubFailure(HubFailure.UNAVAILABLE, host + " 响应超时，请稍后重试", 0, null);
        } catch (IOException error) {
            // Only the kind of the failure is kept: whoever logs a cause logs its text, too.
            throw new HubFailure(HubFailure.UNAVAILABLE,
                    "无法连接 " + host + "（" + error.getClass().getSimpleName() + "），请检查网络后重试", 0, null);
        }
    }

    private static HubFailure refusal(BoundedHttp.Reply reply, Map<String, String> sent) {
        String text = BoundedHttp.remoteText(reply.errorBody(), sent.values());
        return new HubFailure(reply.status() == 404 ? HubFailure.NOT_FOUND : HubFailure.REJECTED,
                "远程服务返回错误 HTTP " + reply.status() + (text.isEmpty() ? "" : ": " + text), reply.status(), null);
    }

    /**
     * Returns the target of a redirect.
     *
     * @param from address that answered
     * @param location value of its header {@code Location}
     * @return the absolute address, not yet checked against a policy
     * @throws HubFailure when it is malformed or leads from another host to this machine
     */
    static URI redirect(URI from, String location) {
        URI next;
        try {
            next = from.resolve(location.strip());
        } catch (IllegalArgumentException error) {
            // The exception repeats the address with its query, so it is not kept as the cause.
            throw new HubFailure(HubFailure.MALFORMED, "重定向地址格式错误", 0, null);
        }
        URI address = BoundedHttp.address(next.toString());
        if (BoundedHttp.isLoopback(address) && !BoundedHttp.isLoopback(from)) {
            // Loopback is allowed for development; a remote host must not lead to the services of this machine.
            throw new HubFailure(HubFailure.HOST_NOT_ALLOWED, "下载地址不能重定向到本机", 0, null);
        }
        return address;
    }

    private static void checkAllowed(URI address, Policy policy) {
        if ("http".equalsIgnoreCase(address.getScheme()) && !policy.isInsecureHttpAllowed()
                && !BoundedHttp.isLoopback(address)) {
            throw new HubFailure(HubFailure.HOST_NOT_ALLOWED, "下载地址必须使用 HTTPS", 0, null);
        }
        // The host rules exist once, in the downloader of the expert packages.
        HubSettings rules = new HubSettings("", "", "", policy.timeout(), true, policy.allowedHosts());
        try {
            new HubPackageDownloader(rules, null).assertHostAllowed(address.toString());
        } catch (HubClient.HubException error) {
            throw new HubFailure(HubFailure.HOST_NOT_ALLOWED,
                    "Hub download_url host 不在白名单: " + address.getHost(), 0, error);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }

    private static void delete(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException error) {
            LOG.warn("A cancelled download could not be removed error={}", error.getClass().getSimpleName());
        }
    }

    /**
     * What a download is allowed to do.
     *
     * @param allowedHosts host rules: a name, a name whose labels may be {@code *}, or a suffix with a leading dot;
     *     empty refuses everything
     * @param maxBytes most bytes of the body
     * @param timeout time for the whole download
     * @param isInsecureHttpAllowed whether plain HTTP is allowed for hosts other than the local one
     * @param isTlsVerified whether the certificate of the host is checked
     */
    public record Policy(List<String> allowedHosts, long maxBytes, Duration timeout, boolean isInsecureHttpAllowed,
            boolean isTlsVerified) {

        public Policy {
            allowedHosts = List.copyOf(allowedHosts);
        }
    }
}
