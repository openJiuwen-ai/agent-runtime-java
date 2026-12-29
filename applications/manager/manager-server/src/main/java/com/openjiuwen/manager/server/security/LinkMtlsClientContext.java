/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.SecureRandom;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * Port of manager_server/security/link_mtls.py ({@code ManagerLinkMTLSConfig.client_ssl_context}: the
 * {@code minimum_version = TLSv1_2} and {@code check_hostname = True} settings of the Python {@code ssl.SSLContext}).
 *
 * <p>A Python {@code SSLContext} carries the protocol floor and the host name check itself, so every connection made
 * from it is restricted. A JSSE {@link SSLContext} does not: those are per-socket/per-engine {@link SSLParameters}.
 * This wrapper applies them to every {@link SSLSocket} and {@link SSLEngine} it creates and to its default
 * parameters (which {@code java.net.http.HttpClient} copies), so the context behaves like the Python one wherever it
 * is passed. Enabled protocols are exactly TLS 1.3 and TLS 1.2; the endpoint identification algorithm is
 * {@code HTTPS} (RFC 2818 host name verification against the host given to {@code createSocket}/
 * {@code createSSLEngine}).
 *
 * @since 2026-12-18
 */
public final class LinkMtlsClientContext extends SSLContext {
    /** Enabled protocols: Python {@code minimum_version = ssl.TLSVersion.TLSv1_2} (TLS 1.2 and newer). */
    static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    /** Endpoint identification algorithm that performs host name verification (Python {@code check_hostname}). */
    static final String HOSTNAME_CHECK = "HTTPS";

    /**
     * Wraps an initialised client context.
     *
     * @param delegate initialised context (key and trust material)
     */
    public LinkMtlsClientContext(SSLContext delegate) {
        super(new Spi(delegate), delegate.getProvider(), delegate.getProtocol());
    }

    /**
     * Client parameters equivalent to the Python context settings: TLS 1.2+ and host name verification.
     *
     * @return new parameters
     */
    public static SSLParameters clientParameters() {
        SSLParameters parameters = new SSLParameters();
        return harden(parameters);
    }

    /**
     * Restricts the protocols to TLS 1.2+ and turns host name verification on.
     *
     * @param parameters parameters to change in place
     * @return {@code parameters}
     */
    static SSLParameters harden(SSLParameters parameters) {
        parameters.setProtocols(PROTOCOLS.clone());
        parameters.setEndpointIdentificationAlgorithm(HOSTNAME_CHECK);
        return parameters;
    }

    private static SSLSocket harden(Socket socket) {
        SSLSocket ssl = (SSLSocket) socket;
        ssl.setSSLParameters(harden(ssl.getSSLParameters()));
        return ssl;
    }

    private static SSLEngine harden(SSLEngine engine) {
        engine.setSSLParameters(harden(engine.getSSLParameters()));
        return engine;
    }

    /** Delegating SPI that hardens everything it hands out. */
    private static final class Spi extends SSLContextSpi {
        private final SSLContext delegate;

        private final SSLSocketFactory sockets;

        Spi(SSLContext delegate) {
            this.delegate = delegate;
            this.sockets = new HardenedSocketFactory(delegate.getSocketFactory());
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom random)
                throws KeyManagementException {
            throw new KeyManagementException("link mTLS client context is already initialised");
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            return sockets;
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return delegate.getServerSocketFactory();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return harden(delegate.createSSLEngine());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return harden(delegate.createSSLEngine(host, port));
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }

        @Override
        protected SSLParameters engineGetDefaultSSLParameters() {
            return harden(delegate.getDefaultSSLParameters());
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            return delegate.getSupportedSSLParameters();
        }
    }

    /** Socket factory whose client sockets are TLS 1.2+ with host name verification. */
    private static final class HardenedSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        HardenedSocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return harden(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            return harden(delegate.createSocket(socket, host, port, autoClose));
        }

        @Override
        public Socket createSocket(Socket socket, InputStream consumed, boolean autoClose) throws IOException {
            return harden(delegate.createSocket(socket, consumed, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return harden(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return harden(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return harden(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return harden(delegate.createSocket(address, port, localAddress, localPort));
        }
    }
}
