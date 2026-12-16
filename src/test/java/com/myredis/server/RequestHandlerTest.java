package com.myredis.server;

import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestHandlerTest {

    @Test
    void lowercasePingFromClientRepliesPong() {
        assertEquals("+PONG\r\n", handle("*1\r\n$4\r\nping\r\n"));
    }

    @Test
    void garbageInputRepliesErrorInsteadOfCrashing() {
        assertTrue(handle("hello\r\n").startsWith("-ERR "));
    }

    @Test
    void emptyArrayRepliesError() {
        assertEquals("-ERR empty command\r\n", handle("*0\r\n"));
    }

    private static String handle(String request) {
        return new String(RequestHandler.withSystemClock().handle(request.getBytes(UTF_8)), UTF_8);
    }
}
