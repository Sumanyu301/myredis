package com.myredis.server;

import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestHandlerTest {

    private final RequestHandler handler = RequestHandler.withSystemClock();
    private final QueryBuffer buffer = new QueryBuffer();

    @Test
    void lowercasePingFromClientRepliesPong() {
        assertEquals("+PONG\r\n", receive("*1\r\n$4\r\nping\r\n"));
    }

    @Test
    void garbageInputRepliesProtocolErrorAndDropsTheBuffer() {
        assertTrue(receive("hello\r\n").startsWith("-ERR Protocol error: "));
        assertEquals(0, buffer.size());
    }

    @Test
    void emptyArrayRepliesError() {
        assertEquals("-ERR empty command\r\n", receive("*0\r\n"));
    }

    @Test
    void pipelinedCommandsAreAllAnsweredInOrder() {
        String pipeline = "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n"
                + "*2\r\n$3\r\nGET\r\n$1\r\nk\r\n"
                + "*1\r\n$4\r\nPING\r\n";

        assertEquals("+OK\r\n$1\r\nv\r\n+PONG\r\n", receive(pipeline));
        assertEquals(0, buffer.size());
    }

    @Test
    void commandSplitAcrossReadsWaitsForTheRest() {
        assertEquals("", receive("*2\r\n$4\r\nPI"));
        assertEquals(10, buffer.size());

        assertEquals("$2\r\nhi\r\n", receive("NG\r\n$2\r\nhi\r\n"));
        assertEquals(0, buffer.size());
    }

    @Test
    void completeCommandIsAnsweredWhileTrailingPartialOneIsKept() {
        assertEquals("+PONG\r\n", receive("*1\r\n$4\r\nPING\r\n*1\r\n$4\r\nPI"));

        assertEquals("+PONG\r\n", receive("NG\r\n"));
    }

    @Test
    void oneBadCommandDoesNotStopTheRestOfThePipeline() {
        assertEquals("-ERR empty command\r\n+PONG\r\n", receive("*0\r\n*1\r\n$4\r\nPING\r\n"));
    }

    @Test
    void blankLinesBetweenCommandsAreSkipped() {
        assertEquals("+PONG\r\n+PONG\r\n", receive("\r\n*1\r\n$4\r\nPING\r\n\r\n*1\r\n$4\r\nPING\r\n"));
    }

    private String receive(String chunk) {
        byte[] bytes = chunk.getBytes(UTF_8);
        buffer.append(bytes, bytes.length);
        return new String(handler.handle(buffer), UTF_8);
    }
}
