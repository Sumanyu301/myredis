package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ListCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Aof aof = new Aof(aofDir.resolve("lists.aof"));
    private final Eval eval = new Eval(store, clock, aof, 64);

    @Test
    void pushesReturnTheNewLengthAndKeepOrder() {
        assertEquals(":2\r\n", run("RPUSH", "q", "b", "c"));
        assertEquals(":4\r\n", run("LPUSH", "q", "a", "z"));
        assertEquals("*4\r\n$1\r\nz\r\n$1\r\na\r\n$1\r\nb\r\n$1\r\nc\r\n", run("LRANGE", "q", "0", "-1"));
        assertEquals(":4\r\n", run("LLEN", "q"));
    }

    @Test
    void lrangeUnderstandsNegativeAndOutOfRangeIndexes() {
        run("RPUSH", "q", "a", "b", "c", "d");

        assertEquals("*2\r\n$1\r\nc\r\n$1\r\nd\r\n", run("LRANGE", "q", "-2", "-1"));
        assertEquals("*2\r\n$1\r\nc\r\n$1\r\nd\r\n", run("LRANGE", "q", "2", "100"));
        assertEquals("*0\r\n", run("LRANGE", "q", "5", "10"));
        assertEquals("*0\r\n", run("LRANGE", "q", "3", "1"));
        assertEquals("*0\r\n", run("LRANGE", "missing", "0", "-1"));
    }

    @Test
    void popsTakeFromEitherEndAndTheKeyDisappearsWhenEmpty() {
        run("RPUSH", "q", "a", "b", "c");

        assertEquals("$1\r\na\r\n", run("LPOP", "q"));
        assertEquals("*2\r\n$1\r\nc\r\n$1\r\nb\r\n", run("RPOP", "q", "5"));
        assertEquals(":0\r\n", run("LLEN", "q"));
        assertEquals("$-1\r\n", run("LPOP", "q"));
        assertEquals("*-1\r\n", run("LPOP", "q", "2"));
        assertEquals("$-1\r\n", run("OBJECT", "ENCODING", "q"));
    }

    @Test
    void listsAndStringsRefuseEachOthersCommands() {
        run("SET", "s", "hello");
        run("RPUSH", "q", "a");
        String wrongType = "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";

        assertEquals(wrongType, run("LPUSH", "s", "x"));
        assertEquals(wrongType, run("LRANGE", "s", "0", "-1"));
        assertEquals(wrongType, run("GET", "q"));
        assertEquals(wrongType, run("INCR", "q"));
    }

    @Test
    void aSmallListIsAListpackAndABigOneBecomesAQuicklist() {
        run("RPUSH", "q", "a");
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "q"));

        for (int i = 0; i < 40; i++) {
            run("RPUSH", "q", "item" + i);
        }
        assertEquals("$9\r\nquicklist\r\n", run("OBJECT", "ENCODING", "q"));
        assertEquals(":41\r\n", run("LLEN", "q"));

        for (int i = 0; i < 38; i++) {
            run("RPOP", "q");
        }
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "q"));
        assertEquals("*3\r\n$1\r\na\r\n$5\r\nitem0\r\n$5\r\nitem1\r\n", run("LRANGE", "q", "0", "-1"));
    }

    @Test
    void expireKeepsTheListAndPexpireatSetsAnAbsoluteDeadline() {
        run("RPUSH", "q", "a");
        assertEquals(":1\r\n", run("EXPIRE", "q", "10"));
        assertEquals(":10\r\n", run("TTL", "q"));
        assertEquals(":1\r\n", run("LLEN", "q"));

        assertEquals(":1\r\n", run("PEXPIREAT", "q", Long.toString(clock.millis() + 3_000)));
        assertEquals(":3\r\n", run("TTL", "q"));
        assertEquals(":1\r\n", run("PEXPIREAT", "q", "1"));
        assertEquals(":0\r\n", run("LLEN", "q"));
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
