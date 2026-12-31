package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SetCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("sets.aof"), Runnable::run));

    @Test
    void saddCountsOnlyNewMembersAndSremCountsRemovedOnes() {
        assertEquals(":3\r\n", run("SADD", "s", "a", "b", "c"));
        assertEquals(":1\r\n", run("SADD", "s", "a", "d"));
        assertEquals(":4\r\n", run("SCARD", "s"));
        assertEquals(":1\r\n", run("SISMEMBER", "s", "d"));
        assertEquals(":0\r\n", run("SISMEMBER", "s", "z"));
        assertEquals(":2\r\n", run("SREM", "s", "a", "b", "zz"));
        assertEquals(":2\r\n", run("SCARD", "s"));
    }

    @Test
    void theKeyDisappearsWhenTheLastMemberIsRemoved() {
        run("SADD", "s", "1");
        run("SREM", "s", "1");
        assertEquals("$-1\r\n", run("OBJECT", "ENCODING", "s"));
        assertEquals(":0\r\n", run("SCARD", "s"));
    }

    @Test
    void integersStayInAnIntsetAndComeBackSorted() {
        run("SADD", "s", "30", "-2", "10");
        assertEquals("$6\r\nintset\r\n", run("OBJECT", "ENCODING", "s"));
        assertEquals("*3\r\n$2\r\n-2\r\n$2\r\n10\r\n$2\r\n30\r\n", run("SMEMBERS", "s"));
    }

    @Test
    void aStringMemberTurnsAnIntsetIntoAListpack() {
        run("SADD", "s", "1", "2");
        run("SADD", "s", "007");
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "s"));
        assertEquals(":1\r\n", run("SISMEMBER", "s", "2"));
        assertEquals(":1\r\n", run("SISMEMBER", "s", "007"));
        assertEquals(":0\r\n", run("SISMEMBER", "s", "7"));
    }

    @Test
    void tooManyIntegersBecomeAHashtable() {
        String[] numbers = IntStream.rangeClosed(1, 513).mapToObj(Integer::toString).toArray(String[]::new);
        sadd("nums", Arrays.copyOf(numbers, 512));
        assertEquals("$6\r\nintset\r\n", run("OBJECT", "ENCODING", "nums"));

        run("SADD", "nums", numbers[512]);
        assertEquals("$9\r\nhashtable\r\n", run("OBJECT", "ENCODING", "nums"));
        assertEquals(":513\r\n", run("SCARD", "nums"));
    }

    @Test
    void aLongMemberOrTooManyStringsBecomeAHashtable() {
        run("SADD", "long", "x".repeat(65));
        assertEquals("$9\r\nhashtable\r\n", run("OBJECT", "ENCODING", "long"));

        String[] words = IntStream.range(0, 129).mapToObj(i -> "w" + i).toArray(String[]::new);
        sadd("many", Arrays.copyOf(words, 128));
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "many"));
        run("SADD", "many", words[128]);
        assertEquals("$9\r\nhashtable\r\n", run("OBJECT", "ENCODING", "many"));
    }

    @Test
    void interUnionAndDiffCombineSets() {
        run("SADD", "a", "1", "2", "3", "x");
        run("SADD", "b", "2", "3", "4");
        run("SADD", "c", "3", "x");

        assertEquals(List.of("3"), members(run("SINTER", "a", "b", "c")));
        assertEquals(List.of("1", "2", "3", "4", "x"), members(run("SUNION", "a", "b", "missing")));
        assertEquals(List.of("1", "x"), members(run("SDIFF", "a", "b", "missing")));
        assertEquals("*0\r\n", run("SINTER", "a", "missing"));
    }

    @Test
    void setsRefuseOtherTypesAndOthersRefuseSets() {
        run("SET", "str", "v");
        run("RPUSH", "list", "v");
        run("SADD", "set", "v");
        String wrongType = "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";

        assertEquals(wrongType, run("SADD", "str", "x"));
        assertEquals(wrongType, run("SMEMBERS", "list"));
        assertEquals(wrongType, run("SINTER", "set", "list"));
        assertEquals(wrongType, run("GET", "set"));
        assertEquals(wrongType, run("LPUSH", "set", "x"));
        assertEquals(wrongType, run("INCR", "set"));
    }

    private static List<String> members(String reply) {
        return Arrays.stream(reply.split("\r\n"))
                .filter(line -> !line.startsWith("*") && !line.startsWith("$"))
                .sorted()
                .collect(Collectors.toList());
    }

    private void sadd(String key, String[] members) {
        String[] args = new String[members.length + 1];
        args[0] = key;
        System.arraycopy(members, 0, args, 1, members.length);
        run("SADD", args);
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
