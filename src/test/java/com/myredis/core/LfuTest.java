package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.SplittableRandom;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LfuTest {

    @TempDir
    static Path aofDir;

    @Test
    void theCounterClimbsLogarithmically() {
        SplittableRandom random = new SplittableRandom(1);
        int counter = Lfu.INIT_VAL;
        int[] checkpoints = {100, 1_000, 10_000, 100_000, 1_000_000};
        int[] counters = new int[checkpoints.length];
        int hits = 0;
        for (int i = 0; i < checkpoints.length; i++) {
            while (hits < checkpoints[i]) {
                counter = Lfu.logIncrement(counter, random);
                hits++;
            }
            counters[i] = counter;
        }
        assertTrue(counters[0] >= 8 && counters[0] <= 13, "100 hits → " + counters[0]);
        assertTrue(counters[1] >= 15 && counters[1] <= 22, "1k hits → " + counters[1]);
        assertTrue(counters[3] >= 130 && counters[3] <= 155, "100k hits → " + counters[3]);
        assertEquals(255, counters[4], "1M hits");
    }

    @Test
    void theCounterDecaysOnePerIdleMinute() {
        long start = 600_000_000L;
        int stamp = (Lfu.minutes(start) << 8) | 20;
        assertEquals(20, Lfu.counter(stamp, start));
        assertEquals(17, Lfu.counter(stamp, start + Duration.ofMinutes(3).toMillis()));
        assertEquals(0, Lfu.counter(stamp, start + Duration.ofHours(1).toMillis()));
    }

    @Test
    void lfuEvictsTheColdKeyEvenIfItWasTouchedLast() {
        ManualClock clock = new ManualClock();
        Store store = new Store(clock, new Random(7), 5, EvictionPolicy.ALLKEYS_LFU, 0.1);
        for (int i = 0; i < 5; i++) {
            store.put("hot" + i, new RedisObject("v", -1));
        }
        for (int round = 0; round < 200; round++) {
            for (int i = 0; i < 4; i++) {
                store.get("hot" + i);
            }
        }
        store.get("hot4");
        store.put("new", new RedisObject("v", -1));
        assertNull(store.peek("hot4"));
        for (int i = 0; i < 4; i++) {
            assertNotNull(store.peek("hot" + i));
        }
    }

    @Test
    void objectFreqAndConfigSetWorkTogether() {
        ManualClock clock = new ManualClock();
        Store store = new Store(clock, new Random(1), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.4);
        Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("lfu.aof"), Runnable::run));
        run(eval, "SET", "k", "v");
        assertTrue(run(eval, "OBJECT", "FREQ", "k").startsWith("-ERR An LFU maxmemory policy is not selected"));

        assertEquals("+OK\r\n", run(eval, "CONFIG", "SET", "maxmemory-policy", "allkeys-lfu"));
        assertEquals("*2\r\n$16\r\nmaxmemory-policy\r\n$11\r\nallkeys-lfu\r\n", run(eval, "CONFIG", "GET", "maxmemory-policy"));
        run(eval, "SET", "fresh", "v");
        assertEquals(":5\r\n", run(eval, "OBJECT", "FREQ", "fresh"));
        assertTrue(run(eval, "OBJECT", "IDLETIME", "fresh").startsWith("-ERR An LFU maxmemory policy is selected"));
        assertTrue(run(eval, "CONFIG", "SET", "maxmemory-policy", "nope").startsWith("-ERR CONFIG SET failed"));
    }

    private static String run(Eval eval, String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
