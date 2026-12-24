// SPDX-FileCopyrightText: Copyright © 2026 The Dymes project authors
//
// SPDX-License-Identifier: Apache-2.0

package io.dymes.client.query;

import io.dymes.exceptions.IllegalResponseException;
import io.helidon.http.Status;
import io.helidon.webclient.api.HttpClientResponse;

import java.util.regex.Pattern;

/**
 * Reads the node's reply to an "open cursor" request.
 */
final class OpenCursorReply {

    /** A cursor id is a 64 bit number, in hexadecimal and without a prefix. */
    private static final Pattern CURSOR_ID = Pattern.compile("[0-9a-fA-F]{1,16}");

    private OpenCursorReply() {
    }

    /**
     * The id of the cursor the node opened. Only a 201 with a cursor id says that it opened one: a node that is
     * stopping answers 200 with an empty body, which must not be read as a query without results.
     *
     * @param response successful response
     * @param query    kind of query, for the error message
     * @return cursor id, as used in the cursor's path
     * @throws IllegalResponseException if the reply isn't a 201 with a cursor id
     */
    static String cursorId(final HttpClientResponse response, final String query) {
        final var body = response.entity().hasEntity() ? response.as(String.class) : "";
        if (response.status().code() != Status.CREATED_201.code() || !CURSOR_ID.matcher(body).matches()) {
            throw new IllegalResponseException("%s was not answered with a cursor, status: [%s] and body [%s]"
                                                       .formatted(query, response.status(), body));
        }
        return "0x" + body;
    }
}
