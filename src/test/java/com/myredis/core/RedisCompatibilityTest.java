package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RedisCompatibilityTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock,
            new Aof(aofDir.resolve("compat-" + System.nanoTime() + ".aof"), Runnable::run));

    @Test
    void scoresPrintLikeRedisGrisu2IncludingItsOccasionalExtraDigit() {
        assertEquals("0.00001", Scores.format(1e-5));
        assertEquals("1e-7", Scores.format(1e-7));
        assertEquals("1.23456e-4", Scores.format(0.000123456));
        assertEquals("1.23456789012e+4", Scores.format(12345.6789012));
        assertEquals("100000000000000000", Scores.format(1e17));
        assertEquals("1e+20", Scores.format(1e20));
        assertEquals("123456789012345680000", Scores.format(123456789012345678901.0));
        assertEquals("1.7976931348623157e+308", Scores.format(Double.MAX_VALUE));
        assertEquals("5e-324", Scores.format(Double.MIN_VALUE));
        assertEquals("5.4299805480111077e+172", Scores.format(5.429980548011108e172));
    }

    @Test
    void hyperLogLogCommandsOnOtherTypesGiveTheGenericWrongTypeError() {
        run("SADD", "s", "a");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("PFADD", "s", "x"));
        run("SET", "plain", "hello");
        assertEquals("-WRONGTYPE Key is not a valid HyperLogLog string value.\r\n", run("PFADD", "plain", "x"));
    }

    @Test
    void aStaleCountKeepsItsOldBytesAndOnlySetsTheTopBit() {
        run("PFADD", "h", "x", "y");
        run("PFCOUNT", "h");
        run("PFADD", "h", "z");
        byte[] bytes = run("GET", "h").substring(run("GET", "h").indexOf("\r\n") + 2).getBytes(ISO_8859_1);
        assertEquals(2, bytes[8]);
        assertEquals((byte) 0x80, bytes[15]);
    }

    @Test
    void anEmptyPfaddStillMarksTheCountStale() {
        run("PFADD", "h");
        String reply = run("GET", "h");
        byte[] bytes = reply.substring(reply.indexOf("\r\n") + 2).getBytes(ISO_8859_1);
        assertEquals((byte) 0x80, bytes[15]);
    }

    @Test
    void aSparseHyperLogLogWithGarbageIsCorruptedNotWrongType() {
        run("PFADD", "h", "a");
        run("APPEND", "h", "f");
        assertEquals("-INVALIDOBJ Corrupted HLL object detected\r\n", run("PFCOUNT", "h", "h"));
    }

    @Test
    void hincrbyRejectsAnIncrementThatIsNotACanonicalInteger() {
        run("SET", "s", "x");
        assertEquals("-ERR value is not an integer or out of range\r\n", run("HINCRBY", "s", "f", "+5"));
    }

    @Test
    void objectSubcommandArityIsCheckedWhenQueuing() {
        Transaction transaction = new Transaction();
        eval.evalAndRespond(new RedisCmd("MULTI", List.of()), transaction);
        String reply = new String(eval.evalAndRespond(new RedisCmd("OBJECT", List.of("ENCODING")), transaction), ISO_8859_1);
        assertEquals("-ERR wrong number of arguments for 'object|encoding' command\r\n", reply);
    }

    @Test
    void aHashStaysAListpackUpTo512FieldsLikeRedis8() {
        List<String> args = new ArrayList<>(List.of("h"));
        for (int i = 0; i < 512; i++) {
            args.add("f" + i);
            args.add("v");
        }
        eval.evalAndRespond(new RedisCmd("HSET", args));
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "h"));
        run("HSET", "h", "one-more", "v");
        assertEquals("$9\r\nhashtable\r\n", run("OBJECT", "ENCODING", "h"));
    }

    @Test
    void aListDecidesToBecomeAQuicklistOncePerPushUsingRawLengths() {
        List<String> first = new ArrayList<>(List.of("l"));
        for (int i = 0; i < 700; i++) {
            first.add("item" + i);
        }
        eval.evalAndRespond(new RedisCmd("RPUSH", first));
        List<String> second = new ArrayList<>(List.of("l"));
        for (int i = 0; i < 130; i++) {
            second.add("item" + i);
        }
        eval.evalAndRespond(new RedisCmd("RPUSH", second));
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "l"));
    }

    @Test
    void longitude180OverflowsIntoTheNextBitLikeRedis() {
        run("GEOADD", "g", "180", "0", "east");
        assertEquals("$17\r\n10133099161583616\r\n", run("ZSCORE", "g", "east"));
        assertEquals("*1\r\n$11\r\n80000000000\r\n", run("GEOHASH", "g", "east"));
    }

    @Test
    void aNegativeScoreDecodesAsCellZero() {
        run("ZADD", "g", "-42", "m");
        assertEquals("*1\r\n*2\r\n$19\r\n-179.99999731779099\r\n$18\r\n-85.05112751263943\r\n", run("GEOPOS", "g", "m"));
    }

    private String run(String... tokens) {
        return new String(eval.evalAndRespond(RedisCmd.fromTokens(List.of(tokens))), ISO_8859_1);
    }
}
