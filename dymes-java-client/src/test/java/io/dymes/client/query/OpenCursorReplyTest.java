// SPDX-FileCopyrightText: Copyright © 2026 The Dymes project authors
//
// SPDX-License-Identifier: Apache-2.0

package io.dymes.client.query;

import com.github.f4b6a3.ulid.Ulid;
import io.dymes.client.DymesClient;
import io.dymes.exceptions.IllegalResponseException;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * How the queries read a node's answers to "open cursor", against a stand-in node.
 */
class OpenCursorReplyTest {

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private DymesClient client;

    /** A stand-in node answering "open cursor" with {@code status} and {@code body}, and the rest with an empty 200. */
    private DymesClient node(final int status, final String body) throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try (var socket = server.accept()) {
                    final var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8));
                    final var request = in.readLine();
                    int length = 0;
                    for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                        if (line.toLowerCase().startsWith("content-length:")) {
                            length = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    in.skip(length);
                    requests.add(request.substring(0, request.lastIndexOf(' ')));
                    final var open = request.startsWith("POST");
                    final var bytes = (open ? body : "").getBytes(UTF_8);
                    final var out = socket.getOutputStream();
                    out.write(("HTTP/1.1 " + (open ? status : 200) + " X\r\nContent-Length: " + bytes.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
                    out.write(bytes);
                    out.flush();
                } catch (IOException e) {
                    // closed
                }
            }
        });
        client = DymesClient.of(Config.just(ConfigSources.create(
                Map.of("http-uri", "http://127.0.0.1:" + server.getLocalPort()))));
        return client;
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        server.close();
    }

    private static Query channel(final DymesClient client) {
        return client.query().channel().of(BigInteger.ONE, Instant.EPOCH, Instant.now());
    }

    private void assertRefused(final Query query) {
        assertThatThrownBy(query::execute).isInstanceOf(IllegalResponseException.class)
                                          .hasMessageContaining("was not answered with a cursor");
        assertThat(requests).containsExactly("POST /api/v1/cursors");
    }

    @Test
    void aStoppingNodesEmpty200IsNotACursorForAChannelQuery() throws IOException {
        assertRefused(channel(node(200, "")));
    }

    @Test
    void aStoppingNodesEmpty200IsNotACursorForARangeQuery() throws IOException {
        assertRefused(node(200, "").query().range().of(Instant.EPOCH, Instant.now()));
    }

    @Test
    void aStoppingNodesEmpty200IsNotACursorForACorrelationQuery() throws IOException {
        assertRefused(node(200, "").query().correlation().of(new Ulid(1, 1)));
    }

    @Test
    void anotherStatusIsRefusedEvenWithAnId() throws IOException {
        assertRefused(channel(node(200, "1f")));
    }

    @Test
    void a201WithoutAnIdIsRefused() throws IOException {
        assertRefused(channel(node(201, "")));
    }

    @Test
    void a201WithSomethingElseIsRefused() throws IOException {
        assertRefused(channel(node(201, "not an id")));
    }

    @Test
    void anIdOfMoreThan64BitsIsRefused() throws IOException {
        assertRefused(channel(node(201, "1ffffffffffffffff")));
    }

    @Test
    void a201WithAnIdOpensTheCursor() throws IOException {
        try (var cursor = channel(node(201, "ffffffffffffffff")).execute()) {
            assertThat(cursor.hasNext()).isFalse();
        }
        assertThat(requests).containsExactly("POST /api/v1/cursors",
                                             "GET /api/v1/cursors/0xffffffffffffffff?batch_size=0x10",
                                             "DELETE /api/v1/cursors/0xffffffffffffffff");
    }
}
