package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class HashCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("hash.aof"), Runnable::run));

    @Test
    void hsetCountsNewFieldsAndHgetReadsThem() {
        assertEquals(":2\r\n", run("HSET", "user:1", "name", "ann", "age", "30"));
        assertEquals(":0\r\n", run("HSET", "user:1", "age", "31"));
        assertEquals("$2\r\n31\r\n", run("HGET", "user:1", "age"));
        assertEquals("$-1\r\n", run("HGET", "user:1", "email"));
        assertEquals(":2\r\n", run("HLEN", "user:1"));
        assertEquals(":1\r\n", run("HEXISTS", "user:1", "name"));
        assertEquals("*4\r\n$4\r\nname\r\n$3\r\nann\r\n$3\r\nage\r\n$2\r\n31\r\n", run("HGETALL", "user:1"));
        assertEquals("*2\r\n$4\r\nname\r\n$3\r\nage\r\n", run("HKEYS", "user:1"));
        assertEquals("*2\r\n$3\r\nann\r\n$2\r\n31\r\n", run("HVALS", "user:1"));
    }

    @Test
    void hdelRemovesFieldsAndTheKeyWhenEmpty() {
        run("HSET", "h", "a", "1", "b", "2");
        assertEquals(":1\r\n", run("HDEL", "h", "a", "nope"));
        assertEquals(":1\r\n", run("HDEL", "h", "b"));
        assertEquals("$-1\r\n", run("OBJECT", "ENCODING", "h"));
    }

    @Test
    void hincrbyCountsAndRefusesNonNumbers() {
        assertEquals(":5\r\n", run("HINCRBY", "stats", "views", "5"));
        assertEquals(":3\r\n", run("HINCRBY", "stats", "views", "-2"));
        run("HSET", "stats", "name", "home");
        assertEquals("-ERR hash value is not an integer\r\n", run("HINCRBY", "stats", "name", "1"));
        run("HSET", "stats", "big", Long.toString(Long.MAX_VALUE));
        assertEquals("-ERR increment or decrement would overflow\r\n", run("HINCRBY", "stats", "big", "1"));
    }

    @Test
    void aSmallHashIsAListpackAndABigOneAHashtable() {
        run("HSET", "h", "f", "v");
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "h"));

        List<String> args = new ArrayList<>(List.of("h"));
        for (int i = 0; i < 512; i++) {
            args.add("f" + i);
            args.add("v" + i);
        }
        eval.evalAndRespond(new RedisCmd("HSET", args));
        assertEquals("$9\r\nhashtable\r\n", run("OBJECT", "ENCODING", "h"));
        assertEquals(":513\r\n", run("HLEN", "h"));
        assertEquals("$4\r\nv511\r\n", run("HGET", "h", "f511"));

        run("HSET", "long", "f", "x".repeat(65));
        assertEquals("$9\r\nhashtable\r\n", run("OBJECT", "ENCODING", "long"));
    }

    @Test
    void hashesAndOtherTypesRefuseEachOther() {
        run("SET", "s", "v");
        run("HSET", "h", "f", "v");
        String wrongType = "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";
        assertEquals(wrongType, run("HSET", "s", "f", "v"));
        assertEquals(wrongType, run("GET", "h"));
        assertEquals(wrongType, run("ZADD", "h", "1", "m"));
        assertEquals("-ERR wrong number of arguments for 'hset' command\r\n", run("HSET", "h", "f", "v", "g"));
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
