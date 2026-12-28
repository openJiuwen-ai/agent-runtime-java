/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The requests of an OAuth login, to addresses that a package or the metadata of a server names.
 *
 * <p>Those addresses are untrusted. Every one has to be HTTPS without credentials and fragment, no redirect is
 * followed, and time and size of an answer are limited. In the personal edition a server on the same machine may use
 * plain HTTP. For a tenant of the enterprise edition the address must also be a public one, because the request comes
 * from inside the operator's network. The name is resolved once for this check and once more for the connection; a name
 * that changes in between reaches an internal server, but the TLS handshake fails there, because that server has no
 * certificate for the name, and no request is sent.
 *
 * @since 2026-12-28
 */
final class McpOAuthHttp {

    /** Time for one request including its whole answer. */
    static final Duration TIMEOUT = Duration.ofSeconds(20);

    /** Metadata and token answers are a few kilobytes. */
    static final int MAX_ANSWER_BYTES = 256 * 1024;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern LOOPBACK = Pattern.compile("localhost|127(?:\\.\\d{1,3}){3}|\\[::1]");

    private final HttpClient client;
    private final Duration timeout;
    private final boolean isTenant;

    /**
     * Creates the access.
     *
     * @param client client that follows no redirect
     * @param timeout time for one request including its answer
     * @param isTenant whether the requests are made for a tenant of the enterprise edition
     */
    McpOAuthHttp(HttpClient client, Duration timeout, boolean isTenant) {
        this.client = client;
        this.timeout = timeout;
        this.isTenant = isTenant;
    }

    /**
     * Creates the client for the constructor.
     *
     * @return a client that follows no redirect: a token request must reach the address that was checked
     */
    static HttpClient newClient() {
        return HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * Returns the same access with less time for a request.
     *
     * @param limit time for one request including its answer
     * @return the access
     */
    McpOAuthHttp within(Duration limit) {
        return new McpOAuthHttp(client, limit.compareTo(timeout) < 0 ? limit : timeout, isTenant);
    }

    /**
     * An answer.
     *
     * @param status HTTP status
     * @param challenge the {@code WWW-Authenticate} headers, joined by commas
     * @param body content, empty for a {@link #probe}
     */
    record Answer(int status, String challenge, byte[] body) {

        /**
         * Reads the content.
         *
         * @return the JSON object
         * @throws McpOAuthException when it is none
         */
        ObjectNode json() throws McpOAuthException {
            JsonNode node;
            try {
                node = MAPPER.readTree(body);
            } catch (IOException e) {
                // Not passed on as the cause: a parser message quotes the content, which can be a token.
                throw new McpOAuthException("OAuth server returned invalid JSON (" + status + ")");
            }
            if (node instanceof ObjectNode object) {
                return object;
            }
            throw new McpOAuthException("OAuth server response must be a JSON object");
        }
    }

    /**
     * Checks the form of an address, without a request.
     *
     * @param address address from a package or from metadata
     * @return the address
     * @throws McpOAuthException when it is not acceptable
     */
    URI secure(String address) throws McpOAuthException {
        URI uri;
        try {
            uri = new URI(address);
        } catch (URISyntaxException e) {
            throw insecure();
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw insecure();
        }
        boolean isLocal = !isTenant && "http".equalsIgnoreCase(uri.getScheme())
                && LOOPBACK.matcher(uri.getHost().toLowerCase(Locale.ROOT)).matches();
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !isLocal) {
            throw insecure();
        }
        return uri;
    }

    /**
     * Reads a metadata document.
     *
     * @param address its address
     * @return the answer
     * @throws McpOAuthException when the address is refused or there is no answer
     */
    Answer get(String address) throws McpOAuthException {
        return send(request(address, "application/json").GET(), MAX_ANSWER_BYTES);
    }

    /**
     * Sends a JSON object.
     *
     * @param address address to send to
     * @param body the object
     * @return the answer
     * @throws McpOAuthException when the address is refused or there is no answer
     */
    Answer postJson(String address, Map<String, Object> body) throws McpOAuthException {
        return send(json(request(address, "application/json"), body), MAX_ANSWER_BYTES);
    }

    /**
     * Sends a form, as token and revocation endpoints expect it.
     *
     * @param address address to send to
     * @param form the fields
     * @return the answer
     * @throws McpOAuthException when the address is refused or there is no answer
     */
    Answer postForm(String address, Map<String, String> form) throws McpOAuthException {
        return send(request(address, "application/json").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encode(form))), MAX_ANSWER_BYTES);
    }

    /**
     * Asks an MCP server without a token, to get its challenge. The content is not read: a server without protection
     * may answer with a stream that never ends.
     *
     * @param address address of the MCP server
     * @param message the first message of the protocol, null for a server that is opened with GET
     * @return the answer without its content
     * @throws McpOAuthException when the address is refused or there is no answer
     */
    Answer probe(String address, Map<String, Object> message) throws McpOAuthException {
        return send(message == null ? request(address, "text/event-stream").GET()
                : json(request(address, "application/json, text/event-stream"), message), 0);
    }

    /**
     * Encodes parameters for a form or a query.
     *
     * @param parameters names and values
     * @return the encoded text
     */
    static String encode(Map<String, String> parameters) {
        return parameters.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    /**
     * Tells whether an address belongs to the public internet. The special ranges are those of the registries described
     * in RFC 6890 (IETF, 2013, https://www.rfc-editor.org/rfc/rfc6890; best current practice).
     *
     * @param address resolved address; the JDK turns an IPv4 address mapped to IPv6 into the IPv4 address
     * @return false for local, private, shared, reserved and multicast addresses
     */
    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        if (bytes.length == 4) {
            boolean isShared = first == 100 && (second & 0xc0) == 64;
            boolean isBenchmark = first == 198 && (second & 0xfe) == 18;
            boolean isProtocol = first == 192 && second == 0 && bytes[2] == 0;
            return first != 0 && first < 240 && !isShared && !isBenchmark && !isProtocol;
        }
        // Only global unicast, 2000::/3, without the tunnels 6to4 and Teredo: those contain an IPv4 address.
        boolean isTunnel = first == 0x20 && (second == 2 || second == 1 && bytes[2] == 0 && bytes[3] == 0);
        return (first & 0xe0) == 0x20 && !isTunnel;
    }

    private HttpRequest.Builder request(String address, String accept) throws McpOAuthException {
        URI uri = secure(address);
        if (isTenant) {
            requirePublic(uri.getHost());
        }
        return HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", accept)
                .header("User-Agent", "JiuwenSwarm/1.0");
    }

    private static void requirePublic(String host) throws McpOAuthException {
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw McpOAuthException.unreachable();
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new McpOAuthException("OAuth endpoints must be public addresses");
            }
        }
    }

    private static HttpRequest.Builder json(HttpRequest.Builder request, Map<String, Object> body) {
        try {
            return request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(body)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("OAuth request cannot be encoded", e);
        }
    }

    private Answer send(HttpRequest.Builder request, int maxBytes) throws McpOAuthException {
        CompletableFuture<HttpResponse<Optional<byte[]>>> pending = client.sendAsync(request.build(),
                info -> new LimitedBody(maxBytes));
        try {
            // The timeout of the request ends with the headers of the answer; this one covers the content, too.
            HttpResponse<Optional<byte[]>> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            byte[] body = response.body()
                    .orElseThrow(() -> new McpOAuthException("OAuth server response is too large"));
            return new Answer(response.statusCode(),
                    String.join(", ", response.headers().allValues("WWW-Authenticate")), body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw McpOAuthException.unreachable();
        } catch (ExecutionException | TimeoutException e) {
            // Without the cause: its text can contain the address with its query.
            throw McpOAuthException.unreachable();
        } finally {
            pending.cancel(true);
        }
    }

    private static McpOAuthException insecure() {
        return new McpOAuthException("OAuth endpoints must be HTTPS URLs without credentials or fragments");
    }

    /** Collects an answer up to a limit; empty when it is larger. With the limit 0 the content is not even read. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<Optional<byte[]>> {

        private final int maxBytes;
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();
        private final CompletableFuture<Optional<byte[]>> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<Optional<byte[]>> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription given) {
            subscription = given;
            if (maxBytes == 0) {
                result.complete(Optional.of(new byte[0]));
                given.cancel();
            } else {
                given.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (result.isDone() || content.size() + buffer.remaining() > maxBytes) {
                    result.complete(Optional.empty());
                    subscription.cancel();
                    return;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                content.write(bytes, 0, bytes.length);
            }
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(Optional.of(content.toByteArray()));
        }
    }
}
