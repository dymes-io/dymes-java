// SPDX-FileCopyrightText: Copyright © 2026 The Dymes project authors
//
// SPDX-License-Identifier: Apache-2.0

package io.dymes.client;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A connection used again after it was idle. Helidon watches an idle connection for as long as the read timeout. The watch
 * reads in slices of 101 ms, and a request sent in the last one fails unless its reply is back first, though the node took it.
 */
class IdleConnectionTest {

    private static final int READ_TIMEOUT_MS = 1010;
    private static final int REPLY_AFTER_MS = 250;

    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger appends = new AtomicInteger();
    private ServerSocket node;
    private volatile int replyAfterMs;
    private volatile boolean closeAfterReply;

    @BeforeEach
    void start() throws IOException {
        node = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(() -> {
            while (true) {
                try {
                    final var socket = node.accept();
                    connections.incrementAndGet();
                    Thread.startVirtualThread(() -> serve(socket));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void stop() throws IOException {
        node.close();
    }

    /** Answers each append on a connection with an id, until the client closes it. */
    private void serve(final Socket socket) {
        try (socket) {
            final var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            while (true) {
                int length = 0;
                String line = in.readLine();
                if (line == null) {
                    return;
                }
                for (; !line.isEmpty(); line = in.readLine()) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                        length = Integer.parseInt(line.substring(15).trim());
                    }
                }
                for (int i = 0; i < length; i++) {
                    in.read();
                }
                pause(replyAfterMs);
                appends.incrementAndGet();
                socket.getOutputStream().write(("HTTP/1.1 201 Created\r\nContent-Type: text/plain\r\nContent-Length: 26\r\n\r\n"
                        + "01ARZ3NDEKTSV4RRFFQ69G5FAV").getBytes(StandardCharsets.US_ASCII));
                if (closeAfterReply) {
                    return;
                }
            }
        } catch (IOException e) {
            // The client closed it.
        }
    }

    private DymesClient client(final String shared) {
        return DymesClient.of(Config.just(ConfigSources.create(Map.of(
                "http-uri", "http://127.0.0.1:" + node.getLocalPort(),
                "read-timeout", "PT" + READ_TIMEOUT_MS / 1000.0 + "S",
                "share-connection-cache", shared))));
    }

    private static void append(final DymesClient client) {
        client.append().withChannel(1).withRouting(1).withPayload("p").commit();
    }

    private static void pause(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aRequestAsTheWatchEndsIsAnswered() {
        for (final var shared : new String[] {"true", "false"}) {
            try (var client = client(shared)) {
                append(client);
                replyAfterMs = REPLY_AFTER_MS;
                pause(READ_TIMEOUT_MS - 50);
                append(client);
                replyAfterMs = 0;
            }
        }
        assertThat(appends).hasValue(4);
    }

    @Test
    void aConnectionInUseIsKept() {
        try (var client = client("false")) {
            for (int i = 0; i < 20; i++) {
                append(client);
            }
        }
        assertThat(connections).hasValue(1);
    }

    @Test
    void clientsShareConnectionsUnlessTheyHaveTheirOwn() {
        try (var one = client("true"); var other = client("true"); var own = client("false")) {
            append(one);
            append(other);
            assertThat(connections).hasValue(1);
            append(own);
            assertThat(connections).hasValue(2);
        }
    }

    @Test
    void aConnectionTheNodeClosedIsNotUsedAgain() {
        try (var client = client("false")) {
            closeAfterReply = true;
            append(client);
            pause(100);
            append(client);
        }
        assertThat(connections).hasValue(2);
    }
}
