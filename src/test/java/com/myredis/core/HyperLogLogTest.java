package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HyperLogLogTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("hll.aof"), Runnable::run));

    @Test
    void countsMatchRealRedisForTheSameInput() {
        assertEquals(":1003\r\n", addUsers("a", 1_000));
        assertEquals(":4970\r\n", addUsers("b", 5_000));
        assertEquals(":100165\r\n", addUsers("c", 100_000));
    }

    @Test
    void aNewHyperLogLogIsSparseAndBecomesDenseAt12304Bytes() {
        addUsers("small", 1_000);
        assertEquals("+sparse\r\n", run("PFDEBUG", "ENCODING", "small"));
        assertEquals(":1900\r\n", run("STRLEN", "small"));

        addUsers("big", 5_000);
        assertEquals("+dense\r\n", run("PFDEBUG", "ENCODING", "big"));
        assertEquals(":12304\r\n", run("STRLEN", "big"));
        assertEquals("$3\r\nraw\r\n", run("OBJECT", "ENCODING", "big"));
    }

    @Test
    void pfaddSaysWhetherAnyRegisterChanged() {
        assertEquals(":1\r\n", run("PFADD", "h", "apple"));
        assertEquals(":0\r\n", run("PFADD", "h", "apple"));
        assertEquals(":1\r\n", run("PFADD", "empty"));
        assertEquals(":0\r\n", run("PFCOUNT", "empty"));
        assertEquals(":0\r\n", run("PFCOUNT", "missing"));
    }

    @Test
    void mergeAndMultiKeyCountGiveTheUnion() {
        run("PFADD", "mon", "ann", "bob", "cat");
        run("PFADD", "tue", "bob", "cat", "dan");
        assertEquals(":4\r\n", run("PFCOUNT", "mon", "tue"));
        assertEquals("+OK\r\n", run("PFMERGE", "week", "mon", "tue"));
        assertEquals(":4\r\n", run("PFCOUNT", "week"));
    }

    @Test
    void theErrorStaysUnderOnePercentAtScale() {
        Random random = new Random(3);
        List<String> batch = new ArrayList<>();
        int n = 500_000;
        for (int i = 0; i < n; i++) {
            batch.add(Long.toHexString(random.nextLong()));
        }
        byte[] hll = HyperLogLog.empty();
        hll = HyperLogLog.add(hll, batch, new boolean[1]);
        long estimate = HyperLogLog.count(HyperLogLog.registers(hll));
        double error = Math.abs(estimate - n) / (double) n;
        assertTrue(error < 0.01, "estimate " + estimate + " error " + error);
    }

    @Test
    void sixBitRegistersSurviveAnEncodeDecodeRoundTrip() {
        Random random = new Random(5);
        byte[] registers = new byte[HyperLogLog.REGISTERS];
        for (int i = 0; i < registers.length; i++) {
            registers[i] = (byte) random.nextInt(52);
        }
        assertArrayEquals(registers, HyperLogLog.decodeDense(HyperLogLog.encodeDense(registers)));

        byte[] sparseRegisters = new byte[HyperLogLog.REGISTERS];
        sparseRegisters[7] = 3;
        sparseRegisters[8] = 3;
        sparseRegisters[16000] = 32;
        assertArrayEquals(sparseRegisters, HyperLogLog.decodeSparse(HyperLogLog.encodeSparse(sparseRegisters)));
    }

    @Test
    void theRunLengthCountsTrailingZerosAfterTheIndexBits() {
        assertEquals(1, HyperLogLog.runLength(1L << 14));
        assertEquals(3, HyperLogLog.runLength(1L << 16));
        assertEquals(51, HyperLogLog.runLength(0));
    }

    @Test
    void ordinaryStringsAreNotHyperLogLogs() {
        run("SET", "s", "hello");
        assertEquals("-WRONGTYPE Key is not a valid HyperLogLog string value.\r\n", run("PFADD", "s", "x"));
        run("RPUSH", "l", "x");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("PFCOUNT", "l"));
    }

    private String addUsers(String key, int n) {
        for (int i = 0; i < n; i += 1000) {
            List<String> args = new ArrayList<>(List.of(key));
            for (int j = i; j < Math.min(n, i + 1000); j++) {
                args.add("user-" + j);
            }
            eval.evalAndRespond(new RedisCmd("PFADD", args));
        }
        return run("PFCOUNT", key);
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
