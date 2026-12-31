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
    void setsSurviveARestartWithTheirEncoding() throws IOException {
        Path file = dir.resolve("sets.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*5\r\n$4\r\nSADD\r\n$4\r\nnums\r\n$1\r\n3\r\n$1\r\n1\r\n$1\r\n2\r\n");
        send(before, "*4\r\n$4\r\nSADD\r\n$5\r\nwords\r\n$2\r\nhi\r\n$1\r\n9\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        RequestHandler after = handlerFor(file);
        assertEquals(2, after.replayAof());

        assertEquals("*3\r\n$1\r\n1\r\n$1\r\n2\r\n$1\r\n3\r\n", send(after, "*2\r\n$8\r\nSMEMBERS\r\n$4\r\nnums\r\n"));
        assertEquals("$6\r\nintset\r\n", send(after, "*3\r\n$6\r\nOBJECT\r\n$8\r\nENCODING\r\n$4\r\nnums\r\n"));
        assertEquals("$8\r\nlistpack\r\n", send(after, "*3\r\n$6\r\nOBJECT\r\n$8\r\nENCODING\r\n$5\r\nwords\r\n"));
    }

    @Test
    void sortedSetsSurviveARestartWithTheirScores() throws IOException {
        Path file = dir.resolve("zsets.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*6\r\n$4\r\nZADD\r\n$1\r\nz\r\n$3\r\n2.5\r\n$1\r\nb\r\n$1\r\n1\r\n$1\r\na\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());

        assertEquals("*4\r\n$1\r\na\r\n$1\r\n1\r\n$1\r\nb\r\n$3\r\n2.5\r\n", send(after, "*5\r\n$6\r\nZRANGE\r\n$1\r\nz\r\n$1\r\n0\r\n$2\r\n-1\r\n$10\r\nWITHSCORES\r\n"));
    }

    @Test
    void geoPointsSurviveARestartBecauseTheyAreJustSortedSetScores() throws IOException {
        Path file = dir.resolve("geo.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*5\r\n$6\r\nGEOADD\r\n$1\r\ng\r\n$9\r\n13.361389\r\n$9\r\n38.115556\r\n$7\r\nPalermo\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());
        assertEquals("$16\r\n3479099956230698\r\n", send(after, "*3\r\n$6\r\nZSCORE\r\n$1\r\ng\r\n$7\r\nPalermo\r\n"));
    }

    @Test
    void hashesSurviveARestart() throws IOException {
        Path file = dir.resolve("hash.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*6\r\n$4\r\nHSET\r\n$1\r\nh\r\n$4\r\nname\r\n$3\r\nann\r\n$3\r\nage\r\n$2\r\n30\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());
        assertEquals("*4\r\n$4\r\nname\r\n$3\r\nann\r\n$3\r\nage\r\n$2\r\n30\r\n", send(after, "*2\r\n$7\r\nHGETALL\r\n$1\r\nh\r\n"));
    }

    @Test
    void aHyperLogLogSurvivesARestartAsABinaryString() throws IOException {
        Path file = dir.resolve("hll.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*5\r\n$5\r\nPFADD\r\n$1\r\nh\r\n$1\r\na\r\n$1\r\nb\r\n$1\r\nc\r\n");
        String bytesBefore = send(before, "*2\r\n$3\r\nGET\r\n$1\r\nh\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());
        assertEquals(bytesBefore, send(after, "*2\r\n$3\r\nGET\r\n$1\r\nh\r\n"));
        assertEquals(":3\r\n", send(after, "*2\r\n$7\r\nPFCOUNT\r\n$1\r\nh\r\n"));
    }

    @Test
    void everyWriteReachesTheFileBeforeItsReplyAndSurvivesARestart() throws IOException {
        Path file = dir.resolve("live.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n");
        send(before, "*3\r\n$5\r\nRPUSH\r\n$1\r\nq\r\n$1\r\na\r\n");
        assertTrue(Files.readString(file, ISO_8859_1).endsWith("*3\r\n$5\r\nRPUSH\r\n$1\r\nq\r\n$1\r\na\r\n"));

        long size = Files.size(file);
        RequestHandler after = handlerFor(file);
        assertEquals(2, after.replayAof());
        assertEquals(size, Files.size(file));
        assertEquals("$1\r\nv\r\n", send(after, "*2\r\n$3\r\nGET\r\n$1\r\nk\r\n"));
    }

    @Test
    void aHalfWrittenLastCommandIsCutOffOnLoad() throws IOException {
        Path file = dir.resolve("torn.aof");
        String whole = "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n";
        Files.writeString(file, whole + "*3\r\n$3\r\nSET\r\n$1\r\nx\r\n$5\r\nhal", ISO_8859_1);

        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());
        assertEquals(whole, Files.readString(file, ISO_8859_1));
        send(after, "*3\r\n$3\r\nSET\r\n$1\r\nz\r\n$1\r\n1\r\n");
        assertEquals(2, handlerFor(file).replayAof());
    }

    @Test
    void aTransactionWithoutItsExecIsRolledBackOnLoad() throws IOException {
        Path file = dir.resolve("multi.aof");
        String whole = "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n";
        Files.writeString(file, whole + "*1\r\n$5\r\nMULTI\r\n*3\r\n$3\r\nSET\r\n$1\r\nx\r\n$1\r\n1\r\n", ISO_8859_1);

        assertEquals(1, handlerFor(file).replayAof());
        assertEquals(whole, Files.readString(file, ISO_8859_1));
    }

    @Test
    void aBloomFilterSurvivesARewriteAndARestart() throws IOException {
        Path file = dir.resolve("bloom.aof");
        RequestHandler before = handlerFor(file);
        send(before, "*4\r\n$7\r\nBF.MADD\r\n$4\r\nseen\r\n$1\r\na\r\n$1\r\nb\r\n");
        send(before, "*1\r\n$12\r\nBGREWRITEAOF\r\n");

        RequestHandler after = handlerFor(file);
        assertEquals(1, after.replayAof());
        assertEquals(":2\r\n", send(after, "*2\r\n$7\r\nBF.CARD\r\n$4\r\nseen\r\n"));
        assertEquals(":1\r\n", send(after, "*3\r\n$9\r\nBF.EXISTS\r\n$4\r\nseen\r\n$1\r\nb\r\n"));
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
