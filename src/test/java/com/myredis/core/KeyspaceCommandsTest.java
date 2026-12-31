package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyspaceCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("keys.aof"), Runnable::run));

    @Test
    void typeNamesEveryKindOfValue() {
        run("SET", "s", "v");
        run("RPUSH", "l", "a");
        run("SADD", "set", "a");
        run("ZADD", "z", "1", "a");
        run("HSET", "h", "f", "v");
        run("PFADD", "hll", "a");
        run("GEOADD", "geo", "13.36", "38.11", "Palermo");
        assertEquals("+string\r\n", run("TYPE", "s"));
        assertEquals("+list\r\n", run("TYPE", "l"));
        assertEquals("+set\r\n", run("TYPE", "set"));
        assertEquals("+zset\r\n", run("TYPE", "z"));
        assertEquals("+hash\r\n", run("TYPE", "h"));
        assertEquals("+string\r\n", run("TYPE", "hll"));
        assertEquals("+zset\r\n", run("TYPE", "geo"));
        assertEquals("+none\r\n", run("TYPE", "missing"));
    }

    @Test
    void existsCountsEveryArgumentIncludingRepeats() {
        run("SET", "a", "1");
        run("SET", "b", "2", "EX", "1");
        assertEquals(":3\r\n", run("EXISTS", "a", "a", "b", "missing"));
        clock.advanceMillis(2_000);
        assertEquals(":0\r\n", run("EXISTS", "b"));
    }

    @Test
    void keysMatchesGlobPatterns() {
        for (String key : List.of("hello", "hallo", "hxllo", "hllo", "heeeello", "user:1", "user:42", "user:x", "a*b", "a?b")) {
            run("SET", key, "v");
        }
        assertEquals(List.of("hallo", "hello", "hxllo"), keys("h?llo"));
        assertEquals(List.of("hallo", "heeeello", "hello", "hllo", "hxllo"), keys("h*llo"));
        assertEquals(List.of("hallo", "hello"), keys("h[ae]llo"));
        assertEquals(List.of("hallo", "hxllo"), keys("h[^e]llo"));
        assertEquals(List.of("hallo", "hello"), keys("h[a-e]llo"));
        assertEquals(List.of("user:1", "user:42"), keys("user:[0-9]*"));
        assertEquals(List.of("a*b"), keys("a\\*b"));
        assertEquals(10, keys("*").size());
    }

    @Test
    void theGlobMatcherHandlesRedisEdgeCases() {
        assertTrue(Glob.matches("a**b", "axxb"));
        assertTrue(Glob.matches("[z-a]", "m"));
        assertTrue(Glob.matches("[abc", "b"));
        assertFalse(Glob.matches("?", ""));
        assertFalse(Glob.matches("a*a*a*a*a*a*a*a*b", "a".repeat(40)));
    }

    @Test
    void arityIsCheckedBeforeAnyCommandRuns() {
        assertEquals("-ERR wrong number of arguments for 'type' command\r\n", run("TYPE"));
        assertEquals("-ERR wrong number of arguments for 'keys' command\r\n", run("KEYS", "a", "b"));
    }

    private List<String> keys(String pattern) {
        String reply = run("KEYS", pattern);
        String[] lines = reply.split("\r\n");
        return java.util.stream.IntStream.range(0, lines.length).filter(i -> i > 0 && i % 2 == 0)
                .mapToObj(i -> lines[i]).sorted().toList();
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
