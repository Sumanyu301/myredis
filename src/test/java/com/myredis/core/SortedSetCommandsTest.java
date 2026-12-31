package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SortedSetCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("zsets.aof"), Runnable::run));

    @Test
    void membersComeBackOrderedByScoreThenName() {
        assertEquals(":4\r\n", run("ZADD", "board", "50", "ann", "80", "bob", "65", "cat", "65", "abe"));
        assertEquals("*4\r\n$3\r\nann\r\n$3\r\nabe\r\n$3\r\ncat\r\n$3\r\nbob\r\n", run("ZRANGE", "board", "0", "-1"));
        assertEquals("*4\r\n$3\r\ncat\r\n$2\r\n65\r\n$3\r\nbob\r\n$2\r\n80\r\n", run("ZRANGE", "board", "-2", "-1", "WITHSCORES"));
        assertEquals(":2\r\n", run("ZRANK", "board", "cat"));
        assertEquals("$2\r\n80\r\n", run("ZSCORE", "board", "bob"));
        assertEquals(":4\r\n", run("ZCARD", "board"));
    }

    @Test
    void updatingAScoreMovesTheMember() {
        run("ZADD", "board", "1", "a", "2", "b", "3", "c");
        assertEquals(":0\r\n", run("ZADD", "board", "10", "a"));
        assertEquals(":2\r\n", run("ZRANK", "board", "a"));
        assertEquals(":1\r\n", run("ZADD", "board", "CH", "0.5", "c"));
        assertEquals("$3\r\n0.5\r\n", run("ZSCORE", "board", "c"));
        assertEquals("$4\r\n12.5\r\n", run("ZINCRBY", "board", "2.5", "a"));
    }

    @Test
    void nxAndXxGuardAddingAndUpdating() {
        run("ZADD", "z", "1", "a");
        assertEquals(":1\r\n", run("ZADD", "z", "NX", "5", "a", "2", "b"));
        assertEquals("$1\r\n1\r\n", run("ZSCORE", "z", "a"));
        assertEquals(":0\r\n", run("ZADD", "z", "XX", "9", "a", "3", "c"));
        assertEquals("$1\r\n9\r\n", run("ZSCORE", "z", "a"));
        assertEquals("$-1\r\n", run("ZSCORE", "z", "c"));
        assertEquals(":0\r\n", run("ZADD", "nothing", "XX", "1", "a"));
        assertEquals("$-1\r\n", run("OBJECT", "ENCODING", "nothing"));
    }

    @Test
    void rangeByScoreUnderstandsInfinityAndExclusiveBounds() {
        run("ZADD", "z", "1", "a", "2", "b", "3", "c", "-inf", "low", "+inf", "high");

        assertEquals("*3\r\n$1\r\na\r\n$1\r\nb\r\n$1\r\nc\r\n", run("ZRANGEBYSCORE", "z", "1", "3"));
        assertEquals("*1\r\n$1\r\nb\r\n", run("ZRANGEBYSCORE", "z", "(1", "(3"));
        assertEquals("*2\r\n$3\r\nlow\r\n$4\r\n-inf\r\n", run("ZRANGEBYSCORE", "z", "-inf", "(1", "WITHSCORES"));
        assertEquals("-ERR min or max is not a float\r\n", run("ZRANGEBYSCORE", "z", "x", "1"));
    }

    @Test
    void aSmallSortedSetIsAListpackAndABigOneASkiplist() {
        run("ZADD", "z", "1", "a");
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "z"));

        List<String> args = new ArrayList<>(List.of("z"));
        for (int i = 0; i < 128; i++) {
            args.add(Integer.toString(i));
            args.add("m" + i);
        }
        eval.evalAndRespond(new RedisCmd("ZADD", args));
        assertEquals("$8\r\nskiplist\r\n", run("OBJECT", "ENCODING", "z"));
        assertEquals(":129\r\n", run("ZCARD", "z"));
        assertEquals(":127\r\n", run("ZRANK", "z", "m126"));
        assertEquals("*2\r\n$4\r\nm126\r\n$4\r\nm127\r\n", run("ZRANGEBYSCORE", "z", "126", "127"));

        run("ZADD", "long", "1", "x".repeat(65));
        assertEquals("$8\r\nskiplist\r\n", run("OBJECT", "ENCODING", "long"));
    }

    @Test
    void zremDeletesTheKeyWhenEmptyAndBadInputIsRejected() {
        run("ZADD", "z", "1", "a", "2", "b");
        assertEquals(":2\r\n", run("ZREM", "z", "a", "b", "nope"));
        assertEquals(":0\r\n", run("ZCARD", "z"));

        assertEquals("-ERR value is not a valid float\r\n", run("ZADD", "z", "abc", "m"));
        assertEquals("-ERR value is not a valid float\r\n", run("ZADD", "z", "nan", "m"));
        assertEquals("-ERR syntax error\r\n", run("ZADD", "z", "1", "a", "2"));
        run("SET", "s", "v");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("ZADD", "s", "1", "a"));
        run("ZADD", "z", "1", "a");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("SMEMBERS", "z"));
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
