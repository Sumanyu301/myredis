package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StringGrowthCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("str.aof"), Runnable::run));

    @Test
    void appendTurnsAnEmbstrIntoARawStringWithSpareRoom() {
        run("SET", "greeting", "hello");
        assertEquals("$6\r\nembstr\r\n", run("OBJECT", "ENCODING", "greeting"));
        assertEquals("+val_sds_len:5, val_sds_avail:0, val_sds_header:sdshdr8\r\n", run("DEBUG", "SDSLEN", "greeting"));

        assertEquals(":11\r\n", run("APPEND", "greeting", " world"));
        assertEquals("$3\r\nraw\r\n", run("OBJECT", "ENCODING", "greeting"));
        assertEquals("+val_sds_len:11, val_sds_avail:11, val_sds_header:sdshdr8\r\n", run("DEBUG", "SDSLEN", "greeting"));
        assertEquals("$11\r\nhello world\r\n", run("GET", "greeting"));
    }

    @Test
    void appendOnAMissingKeyIsJustASet() {
        assertEquals(":3\r\n", run("APPEND", "k", "abc"));
        assertEquals("$6\r\nembstr\r\n", run("OBJECT", "ENCODING", "k"));
    }

    @Test
    void appendKeepsTheTtlAndIncrStillWorksOnARawNumber() {
        run("SET", "n", "1", "EX", "100");
        run("APPEND", "n", "2");
        assertEquals(":100\r\n", run("TTL", "n"));
        assertEquals(":13\r\n", run("INCR", "n"));
        assertEquals("$3\r\nint\r\n", run("OBJECT", "ENCODING", "n"));
    }

    @Test
    void strlenAndGetrangeFollowRedisIndexing() {
        run("SET", "s", "This is a string");
        assertEquals(":16\r\n", run("STRLEN", "s"));
        assertEquals("$4\r\nThis\r\n", run("GETRANGE", "s", "0", "3"));
        assertEquals("$3\r\ning\r\n", run("GETRANGE", "s", "-3", "-1"));
        assertEquals("$16\r\nThis is a string\r\n", run("GETRANGE", "s", "0", "-1"));
        assertEquals("$6\r\nstring\r\n", run("GETRANGE", "s", "10", "100"));
        assertEquals("$0\r\n\r\n", run("GETRANGE", "s", "5", "3"));
        assertEquals(":0\r\n", run("STRLEN", "missing"));
    }

    @Test
    void stringCommandsRefuseOtherTypes() {
        run("RPUSH", "l", "a");
        String wrongType = "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";
        assertEquals(wrongType, run("APPEND", "l", "x"));
        assertEquals(wrongType, run("STRLEN", "l"));
        run("SET", "num", "42");
        assertEquals("-ERR Not an sds encoded string.\r\n", run("DEBUG", "SDSLEN", "num"));
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
