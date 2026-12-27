package com.myredis.server;

import com.myredis.core.Aof;
import com.myredis.core.Eval;
import com.myredis.core.EvictionPolicy;
import com.myredis.core.ManualClock;
import com.myredis.core.Store;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AofReplayTest {

    @TempDir
    Path dir;

    private final ManualClock clock = new ManualClock();

    @Test
    void rewriteStoresLiveKeysAsSetCommandsWithAbsoluteDeadlines() throws IOException {
        RequestHandler handler = handlerFor(dir.resolve("a.aof"));
        send(handler, "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n");
        send(handler, "*5\r\n$3\r\nSET\r\n$1\r\nt\r\n$1\r\nw\r\n$2\r\nEX\r\n$2\r\n10\r\n");
        send(handler, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        String saved = Files.readString(dir.resolve("a.aof"), ISO_8859_1);
        String deadline = Long.toString(clock.millis() + 10_000);
        assertTrue(saved.contains("*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n"));
        assertTrue(saved.contains("*5\r\n$3\r\nSET\r\n$1\r\nt\r\n$1\r\nw\r\n$4\r\nPXAT\r\n$" + deadline.length() + "\r\n" + deadline + "\r\n"));
        assertFalse(Files.exists(dir.resolve("a.aof.tmp")));
    }

    @Test
    void expiredKeysAreLeftOutOfTheRewrite() throws IOException {
        RequestHandler handler = handlerFor(dir.resolve("b.aof"));
        send(handler, "*5\r\n$3\r\nSET\r\n$1\r\nt\r\n$1\r\nw\r\n$2\r\nEX\r\n$1\r\n1\r\n");
        clock.advanceMillis(1_000);
        send(handler, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        assertEquals(0, Files.size(dir.resolve("b.aof")));
    }

    @Test
    void replayRestoresKeysAndKeepsTheOriginalDeadline() throws IOException {
        Path file = dir.resolve("c.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n");
        send(before, "*5\r\n$3\r\nSET\r\n$1\r\nt\r\n$1\r\nw\r\n$2\r\nEX\r\n$2\r\n10\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        clock.advanceMillis(4_000);
        RequestHandler after = handlerFor(file);
        assertEquals(2, after.replayAof());

        assertEquals("$1\r\nv\r\n", send(after, "*2\r\n$3\r\nGET\r\n$1\r\nk\r\n"));
        assertEquals(":6\r\n", send(after, "*2\r\n$3\r\nTTL\r\n$1\r\nt\r\n"));
    }

    @Test
    void listsSurviveARestartWithTheirOrderAndDeadline() throws IOException {
        Path file = dir.resolve("lists.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*5\r\n$5\r\nRPUSH\r\n$1\r\nq\r\n$1\r\na\r\n$1\r\nb\r\n$3\r\n300\r\n");
        send(before, "*3\r\n$6\r\nEXPIRE\r\n$1\r\nq\r\n$2\r\n10\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        clock.advanceMillis(4_000);
        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());

        assertEquals("*3\r\n$1\r\na\r\n$1\r\nb\r\n$3\r\n300\r\n", send(after, "*4\r\n$6\r\nLRANGE\r\n$1\r\nq\r\n$1\r\n0\r\n$2\r\n-1\r\n"));
        assertEquals(":6\r\n", send(after, "*2\r\n$3\r\nTTL\r\n$1\r\nq\r\n"));
    }

    @Test
    void replayWithNoFileStartsEmpty() throws IOException {
        assertEquals(0, handlerFor(dir.resolve("missing.aof")).replayAof());
    }

    private RequestHandler handlerFor(Path file) {
        Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_RANDOM, 0.40);
        Aof aof = new Aof(file, Runnable::run);
        return new RequestHandler(store, new Eval(store, clock, aof), aof);
    }

    private static String send(RequestHandler handler, String request) {
        QueryBuffer buffer = new QueryBuffer();
        byte[] bytes = request.getBytes(ISO_8859_1);
        buffer.append(bytes, bytes.length);
        return new String(handler.handle(buffer), ISO_8859_1);
    }
}
