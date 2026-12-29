/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Sends one GET request and passes the body on while it arrives, up to a size and a point in time. It follows no
 * redirect, because the caller has to check the next address first.
 *
 * @since 2026-12-28
 */
final class BoundedHttp {
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final int MAX_ERROR_BYTES = 16 * 1024;
    private static final int MAX_REMOTE_TEXT = 300;
    private static final ObjectMapper JSON = new ObjectMapper();

    private BoundedHttp() {
    }

    /**
     * Parses an address and refuses one that carries a user name or a password.
     *
     * @param text the address
     * @return the address with a scheme and a host
     * @throws HubFailure when it is no absolute HTTP address
     */
    static URI address(String text) {
        URI address;
        try {
            address = URI.create(URI.create(text == null ? "" : text.strip()).toASCIIString());
        } catch (IllegalArgumentException error) {
            // The exception repeats the address with its query, so it is not kept as the cause.
            throw new HubFailure(HubFailure.MALFORMED, "地址格式错误", 0, null);
        }
        boolean isHttp = "http".equalsIgnoreCase(address.getScheme()) || "https".equalsIgnoreCase(address.getScheme());
        if (!isHttp || address.getHost() == null) {
            throw new HubFailure(HubFailure.MALFORMED, "地址必须是 HTTP 或 HTTPS 地址", 0, null);
        }
        if (address.getRawUserInfo() != null) {
            throw new HubFailure(HubFailure.HOST_NOT_ALLOWED, "地址不能包含用户信息", 0, null);
        }
        return address;
    }

    /**
     * Tells whether an address names this machine.
     *
     * @param address an address with a host, as {@link #address(String)} returns it
     * @return whether the host is {@code localhost}, {@code 127.0.0.1} or {@code [::1]}
     */
    static boolean isLoopback(URI address) {
        return LOOPBACK_HOSTS.stream().anyMatch(host -> host.equalsIgnoreCase(address.getHost()));
    }

    /**
     * Returns the point in time a request started now has to end.
     *
     * @param timeout time for the request
     * @return the time in the scale of {@link System#nanoTime()}
     */
    static long deadline(Duration timeout) {
        return System.nanoTime() + timeout.toNanos();
    }

    /**
     * Sends the request and writes the body of a successful answer to the sink.
     *
     * @param request the request
     * @param sink receives the body when the status is 2xx; written by another thread until this method returns
     * @param maxBytes most bytes written to the sink
     * @return the answer
     * @throws IOException when the connection fails
     * @throws TimeoutException when the whole answer did not arrive in time
     */
    static Reply get(Request request, OutputStream sink, long maxBytes) throws IOException, TimeoutException {
        HttpRequest message = message(request);
        HttpClient client = request.isTlsVerified() ? Clients.VERIFYING : Unverified.CLIENT;
        CompletableFuture<HttpResponse<Reply>> exchange = client.sendAsync(message,
                info -> new Receiver(info, sink, maxBytes));
        try {
            if (!InterruptibleWaits.isDone(exchange, Duration.ofNanos(request.deadline() - System.nanoTime()))) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new HubFailure(HubFailure.UNAVAILABLE, "请求已中断", 0, null);
                }
                throw new TimeoutException("No whole answer in time");
            }
            return exchange.join().body();
        } catch (CompletionException error) {
            if (error.getCause() instanceof IOException failure) {
                throw failure;
            }
            if (error.getCause() instanceof HubFailure failure) {
                throw failure;
            }
            throw new IOException(error.getCause());
        } finally {
            // Closes the connection after a timeout or an interrupt; a finished exchange is not affected.
            exchange.cancel(true);
        }
    }

    private static HttpRequest message(Request request) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(request.address()).GET();
            request.headers().forEach(builder::setHeader);
            return builder.build();
        } catch (IllegalArgumentException error) {
            // The exception repeats the header, which may be a credential, so it is not kept as the cause.
            throw new HubFailure(HubFailure.MALFORMED, "请求头格式错误", 0, null);
        }
    }

    /**
     * Returns what the remote side says about a refused request: the {@code message} of its JSON answer, also inside
     * {@code detail}.
     *
     * @param body body of the answer
     * @param secrets credentials or header values that must not appear in the text
     * @return one shortened line, empty when there is no such text
     */
    static String remoteText(byte[] body, Collection<String> secrets) {
        JsonNode answer;
        try {
            answer = JSON.readTree(body);
        } catch (IOException error) {
            // An error page of a proxy says nothing the user could use; the status is reported anyway.
            return "";
        }
        String text = List.of("/message", "/detail/message", "/detail").stream().map(answer::at)
                .filter(JsonNode::isTextual).map(node -> node.textValue().strip()).filter(value -> !value.isEmpty())
                .findFirst().orElse("");
        for (String secret : secrets) {
            // A header holds the scheme in front of the credential, and the remote side may repeat only the latter.
            String credential = secret.substring(secret.lastIndexOf(' ') + 1);
            text = credential.isEmpty() ? text : text.replace(credential, "***");
        }
        text = text.replaceAll("[\\p{Cntrl}\\s]+", " ");
        return text.length() <= MAX_REMOTE_TEXT ? text : text.substring(0, MAX_REMOTE_TEXT);
    }

    /**
     * One request.
     *
     * @param address address
     * @param headers request headers
     * @param isTlsVerified whether the certificate is checked
     * @param deadline when the whole answer must have arrived, from {@link BoundedHttp#deadline(Duration)}
     */
    record Request(URI address, Map<String, String> headers, boolean isTlsVerified, long deadline) {
    }

    /**
     * One answer.
     *
     * @param status HTTP status
     * @param headers headers
     * @param isTooLarge whether the body of a successful answer exceeds the limit and was cut
     * @param errorBody start of the body of any other answer
     */
    record Reply(int status, HttpHeaders headers, boolean isTooLarge, byte[] errorBody) {
        boolean isSuccess() {
            return status >= 200 && status < 300;
        }
    }

    /** Writes the body while it arrives and ends the connection at the limit. */
    private static final class Receiver implements HttpResponse.BodySubscriber<Reply> {
        private final CompletableFuture<Reply> reply = new CompletableFuture<>();
        private final ByteArrayOutputStream errorBody = new ByteArrayOutputStream();
        private final HttpResponse.ResponseInfo info;
        private final boolean isSuccess;
        private final OutputStream sink;
        private final long limit;
        private Flow.Subscription subscription;
        private long count;

        Receiver(HttpResponse.ResponseInfo info, OutputStream sink, long maxBytes) {
            this.info = info;
            this.isSuccess = info.statusCode() >= 200 && info.statusCode() < 300;
            if (isSuccess) {
                this.sink = sink;
                this.limit = maxBytes;
            } else {
                this.sink = errorBody;
                this.limit = MAX_ERROR_BYTES;
            }
        }

        @Override
        public CompletionStage<Reply> getBody() {
            return reply;
        }

        @Override
        public void onSubscribe(Flow.Subscription started) {
            subscription = started;
            if (info.headers().firstValueAsLong("Content-Length").orElse(0) > limit) {
                stop();
            } else {
                started.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (reply.isDone()) {
                    return;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                count += bytes.length;
                if (count > limit) {
                    stop();
                    return;
                }
                try {
                    sink.write(bytes);
                } catch (IOException error) {
                    subscription.cancel();
                    reply.completeExceptionally(new HubFailure(HubFailure.UNAVAILABLE,
                            "下载内容无法写入（" + error.getClass().getSimpleName() + "）", info.statusCode(), error));
                }
            }
        }

        @Override
        public void onError(Throwable error) {
            reply.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            finish(false);
        }

        private void stop() {
            subscription.cancel();
            finish(isSuccess);
        }

        private void finish(boolean isTooLarge) {
            reply.complete(new Reply(info.statusCode(), info.headers(), isTooLarge, errorBody.toByteArray()));
        }
    }

    /** Shared clients: each one owns a thread and its connections. */
    private static final class Clients {
        private static final HttpClient VERIFYING = builder().build();

        private static HttpClient.Builder builder() {
            return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER);
        }
    }

    /** Created only when an administrator turned the certificate check of a source off. */
    private static final class Unverified {
        private static final HttpClient CLIENT = Clients.builder().sslContext(context()).build();

        private static SSLContext context() {
            try {
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new TrustManager[] {new AnyCertificate()}, new SecureRandom());
                return context;
            } catch (GeneralSecurityException error) {
                throw new IllegalStateException("TLS is not available", error);
            }
        }
    }

    /** Accepts every certificate; the extended form also switches the check of the host name off, as in Python. */
    private static final class AnyCertificate extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) {
            // Nothing is checked, see the class comment.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket) {
            // Nothing is checked, see the class comment.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine) {
            // Nothing is checked, see the class comment.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) {
            // Nothing is checked, see the class comment.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket) {
            // Nothing is checked, see the class comment.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine) {
            // Nothing is checked, see the class comment.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
