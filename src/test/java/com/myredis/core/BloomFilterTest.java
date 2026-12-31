package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BloomFilterTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("bf.aof"), Runnable::run));

    @Test
    void theSizingMatchesTheTextbookFormulas() {
        BloomFilter.Layer layer = new BloomFilter(0.01, 1000, 2, true).layers().get(0);
        assertEquals(9586, layer.bits());
        assertEquals(7, layer.hashes());
    }

    @Test
    void thereAreNoFalseNegativesAndFalsePositivesStayNearTheTarget() {
        BloomFilter filter = new BloomFilter(0.01, 100_000, 2, true);
        for (int i = 0; i < 100_000; i++) {
            filter.add("member-" + i);
        }
        for (int i = 0; i < 100_000; i++) {
            assertTrue(filter.contains("member-" + i));
        }
        int falsePositives = 0;
        for (int i = 0; i < 100_000; i++) {
            if (filter.contains("stranger-" + i)) {
                falsePositives++;
            }
        }
        double rate = falsePositives / 100_000.0;
        assertTrue(rate < 0.0115, "false positive rate " + rate);
    }

    @Test
    void aFullFilterGrowsANewLayerWithTwiceTheRoomAndHalfTheError() {
        BloomFilter filter = BloomFilter.withDefaults();
        for (int i = 0; i < 1_000; i++) {
            filter.add("item-" + i);
        }
        List<BloomFilter.Layer> layers = filter.layers();
        assertEquals(4, layers.size());
        assertEquals(1_500, filter.capacity());
        assertTrue(layers.get(3).hashes() > layers.get(0).hashes());
        int falsePositives = 0;
        for (int i = 0; i < 100_000; i++) {
            if (filter.contains("stranger-" + i)) {
                falsePositives++;
            }
        }
        assertTrue(falsePositives / 100_000.0 < 0.02, "compound rate " + falsePositives / 100_000.0);
    }

    @Test
    void commandsBehaveLikeRedisBloom() {
        assertEquals(":1\r\n", run("BF.ADD", "seen", "apple"));
        assertEquals(":0\r\n", run("BF.ADD", "seen", "apple"));
        assertEquals("*3\r\n:0\r\n:1\r\n:1\r\n", run("BF.MADD", "seen", "apple", "pear", "plum"));
        assertEquals(":1\r\n", run("BF.EXISTS", "seen", "pear"));
        assertEquals(":0\r\n", run("BF.EXISTS", "seen", "kiwi"));
        assertEquals(":0\r\n", run("BF.EXISTS", "missing", "kiwi"));
        assertEquals("*2\r\n:1\r\n:0\r\n", run("BF.MEXISTS", "seen", "plum", "kiwi"));
        assertEquals(":3\r\n", run("BF.CARD", "seen"));
        assertEquals("+MBbloom--\r\n", run("TYPE", "seen"));
        assertTrue(run("BF.INFO", "seen").startsWith("*10\r\n$8\r\nCapacity\r\n:100\r\n"));
        assertEquals("-ERR not found\r\n", run("BF.INFO", "missing"));
    }

    @Test
    void reserveValidatesItsArgumentsAndNonScalingFiltersFillUp() {
        assertEquals("-ERR (0 < error rate range < 1)\r\n", run("BF.RESERVE", "f", "1.5", "100"));
        assertEquals("-ERR (capacity should be larger than 0)\r\n", run("BF.RESERVE", "f", "0.01", "0"));
        assertEquals("+OK\r\n", run("BF.RESERVE", "f", "0.01", "2", "NONSCALING"));
        assertEquals("-ERR item exists\r\n", run("BF.RESERVE", "f", "0.01", "2"));
        run("BF.ADD", "f", "a");
        run("BF.ADD", "f", "b");
        assertEquals("-ERR non scaling filter is full\r\n", run("BF.ADD", "f", "c"));
    }

    @Test
    void typesDoNotMix() {
        run("SET", "s", "v");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("BF.ADD", "s", "x"));
        run("BF.ADD", "b", "x");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("GET", "b"));
    }

    @Test
    void aDumpLoadsBackIntoTheSameFilter() {
        for (int i = 0; i < 500; i++) {
            run("BF.ADD", "big", "x" + i);
        }
        String dump = BloomFilter.load(store.peek("big").bloom().dump()).dump();
        assertEquals(store.peek("big").bloom().dump(), dump);
        assertEquals("+OK\r\n", run("BF.LOADCHUNK", "copy", "1", dump));
        assertEquals(run("BF.CARD", "big"), run("BF.CARD", "copy"));
        assertEquals(":1\r\n", run("BF.EXISTS", "copy", "x499"));
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
