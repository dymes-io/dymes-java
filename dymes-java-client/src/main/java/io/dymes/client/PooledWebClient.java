// SPDX-FileCopyrightText: Copyright © 2026 The Dymes project authors
//
// SPDX-License-Identifier: Apache-2.0

package io.dymes.client;

import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.tls.Tls;
import io.helidon.http.Method;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.HttpClientRequest;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientConfig;
import io.helidon.webclient.api.WebClientCookieManager;
import io.helidon.webclient.spi.Protocol;
import io.helidon.webclient.spi.ProtocolConfig;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * Sends a web client's requests over connections that are kept here, instead of in Helidon's own pool.
 * <p>
 * Helidon watches an idle connection, to learn that the other end closed it, for as long as the read timeout. It gives a
 * connection out right up to the end of that watch, and a request whose reply isn't back by then fails with "Exception in
 * socket monitor thread" (Helidon 4.5.8 too). The node may well have stored the message, so it can't be sent again. Here a
 * connection isn't used again once it has been idle for half of its watch.
 */
final class PooledWebClient implements WebClient {

    private static final List<String> HTTP_1_1 = List.of("http/1.1");
    /** Below this, a watch is too short for its half to be worth anything: Helidon reads in slices of 101 ms. */
    private static final Duration SHORTEST_IDLE = Duration.ofMillis(250);
    /** One for all, as connections are shared by equal keys. */
    private static final Tls NO_TLS = Tls.builder().enabled(false).build();
    private static final Pool SHARED = new Pool();

    private final WebClient client;
    private final Pool pool;
    private final ConnectionKey node;

    /**
     * @param client whose requests to send, all of them to its base URI
     * @param shared whether to share connections with the other clients in the JVM that ask for it
     */
    PooledWebClient(final WebClient client, final boolean shared) {
        this.client = client;
        this.pool = shared ? SHARED : new Pool();
        final WebClientConfig config = client.prototype();
        final ClientUri uri = config.baseUri().orElseThrow();
        this.node = ConnectionKey.create(uri.scheme(), uri.host(), uri.port(),
                                         "https".equals(uri.scheme()) ? config.tls() : NO_TLS,
                                         config.dnsResolver(), config.dnsAddressLookup(), config.proxy());
    }

    @Override
    public HttpClientRequest method(final Method method) {
        return this.client.method(method).connection(new Borrowed());
    }

    /** Closes the connections, unless they are shared. */
    @Override
    public void closeResource() {
        if (this.pool != SHARED) {
            this.pool.close();
        }
        this.client.closeResource();
    }

    @Override
    public WebClientConfig prototype() {
        return this.client.prototype();
    }

    @Override
    public <T, C extends ProtocolConfig> T client(final Protocol<T, C> protocol, final C protocolConfig) {
        return this.client.client(protocol, protocolConfig);
    }

    @Override
    public <T, C extends ProtocolConfig> T client(final Protocol<T, C> protocol) {
        return this.client.client(protocol);
    }

    @Override
    public ExecutorService executor() {
        return this.client.executor();
    }

    @Override
    public WebClientCookieManager cookieManager() {
        return this.client.cookieManager();
    }

    /** One request's connection: taken when the request is sent, not when it is built, so that one never sent holds none. */
    private final class Borrowed implements ClientConnection {

        private ClientConnection taken;
        private Duration readTimeout = Duration.ZERO;

        private ClientConnection taken() {
            if (this.taken == null) {
                this.taken = pool.take(node);
                if (this.taken == null) {
                    this.taken = TcpClientConnection
                            .create(client, node, HTTP_1_1, c -> false, c -> { })
                            .connect();
                }
            }
            return this.taken;
        }

        @Override
        public void readTimeout(final Duration timeout) {
            this.readTimeout = timeout;
            taken().readTimeout(timeout);
        }

        @Override
        public DataReader reader() {
            return taken().reader();
        }

        @Override
        public DataWriter writer() {
            return taken().writer();
        }

        @Override
        public String channelId() {
            return taken().channelId();
        }

        @Override
        public HelidonSocket helidonSocket() {
            return taken().helidonSocket();
        }

        @Override
        public boolean isConnected() {
            return taken().isConnected();
        }

        @Override
        public boolean allowExpectContinue() {
            return taken().allowExpectContinue();
        }

        @Override
        public void allowExpectContinue(final boolean allow) {
            taken().allowExpectContinue(allow);
        }

        @Override
        public void releaseResource() {
            if (this.taken != null && !pool.keep(node, this.taken, this.readTimeout)) {
                this.taken.closeResource();
            }
        }

        @Override
        public void closeResource() {
            if (this.taken != null) {
                this.taken.closeResource();
            }
        }
    }

    private static final class Pool {

        private record Idle(ClientConnection connection, long until) {

            boolean over(final long now) {
                return now - this.until >= 0 || !this.connection.isConnected();
            }
        }

        private static final int MOST_PER_NODE = 256;

        private final Map<ConnectionKey, Deque<Idle>> idle = new HashMap<>();
        private boolean closed;

        /** The one used last, so that those not needed grow old. */
        private ClientConnection take(final ConnectionKey node) {
            final var old = new ArrayList<Idle>();
            try {
                synchronized (this) {
                    if (this.closed) {
                        throw new IllegalStateException("Connection cache is closed");
                    }
                    final var connections = this.idle.get(node);
                    final long now = System.nanoTime();
                    while (connections != null && !connections.isEmpty()) {
                        final var newest = connections.pollLast();
                        if (!newest.over(now)) {
                            return newest.connection();
                        }
                        old.add(newest);
                    }
                    return null;
                }
            } finally {
                old.forEach(i -> i.connection().closeResource());
            }
        }

        /** Whether it was kept. If not, it is the caller's to close. */
        private boolean keep(final ConnectionKey node, final ClientConnection connection, final Duration watched) {
            final Duration half = watched.dividedBy(2);
            if (half.compareTo(SHORTEST_IDLE) < 0 || !connection.isConnected()) {
                return false;
            }
            final var old = new ArrayList<Idle>();
            final boolean kept;
            synchronized (this) {
                final var connections = this.idle.computeIfAbsent(node, n -> new ArrayDeque<>());
                final long now = System.nanoTime();
                while (!connections.isEmpty() && connections.peekFirst().over(now)) {
                    old.add(connections.pollFirst());
                }
                kept = !this.closed && connections.size() < MOST_PER_NODE;
                if (kept) {
                    // Before anyone else can take it: the watch must not start on a connection in use.
                    connection.helidonSocket().idle();
                    connections.addLast(new Idle(connection, now + half.toNanos()));
                }
            }
            old.forEach(i -> i.connection().closeResource());
            return kept;
        }

        private void close() {
            final var all = new ArrayList<Idle>();
            synchronized (this) {
                this.closed = true;
                this.idle.values().forEach(all::addAll);
                this.idle.clear();
            }
            all.forEach(i -> i.connection().closeResource());
        }
    }
}
