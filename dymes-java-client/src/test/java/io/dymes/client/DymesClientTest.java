// SPDX-FileCopyrightText: Copyright © 2026 The Dymes project authors
//
// SPDX-License-Identifier: Apache-2.0

package io.dymes.client;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The client's connection pool, told apart by what closing the client does to it. Nothing listens at the address.
 */
class DymesClientTest {

    private static final String NOWHERE = "http://127.0.0.1:1";

    private static void appendAfterClose(final Map<String, String> settings) {
        final var client = DymesClient.of(Config.just(ConfigSources.create(settings)));
        client.close();
        client.append().withChannel(1).withRouting(1).withPayload("p").commit();
    }

    @Test
    void theSharedPoolOutlivesTheClient() {
        assertThatThrownBy(() -> appendAfterClose(Map.of("http-uri", NOWHERE)))
                .hasStackTraceContaining("Connection refused");
    }

    @Test
    void aPoolOfItsOwnIsClosedWithTheClient() {
        assertThatThrownBy(() -> appendAfterClose(Map.of("http-uri", NOWHERE, "share-connection-cache", "false")))
                .hasStackTraceContaining("Connection cache is closed");
    }
}
