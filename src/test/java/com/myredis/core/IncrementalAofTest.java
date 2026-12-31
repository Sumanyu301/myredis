package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncrementalAofTest {

    @TempDir
    Path dir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final AtomicLong now = new AtomicLong(10_000);
    private final List<Runnable> fsyncs = new ArrayList<>();

    @Test
    void onlyWritesThatSucceedAreLogged() throws IOException {
        Aof aof = aof("w.aof");
        Eval eval = new Eval(store, clock, aof);
        run(eval, "SET", "k", "v");
        run(eval, "GET", "k");
        run(eval, "LPUSH", "k", "x");
        run(eval, "RPUSH", "q", "a", "b");
        aof.flush();
        assertEquals(resp("SET", "k", "v") + resp("RPUSH", "q", "a", "b"), read("w.aof"));
    }

    @Test
    void relativeTimesAreLoggedAsAbsoluteDeadlines() throws IOException {
        Aof aof = aof("t.aof");
        Eval eval = new Eval(store, clock, aof);
        long deadline = clock.millis() + 10_000;
        run(eval, "SET", "s", "v", "EX", "10");
        run(eval, "SET", "k", "v");
        run(eval, "EXPIRE", "k", "10");
        run(eval, "EXPIRE", "missing", "10");
        run(eval, "EXPIRE", "k", "0");
        aof.flush();
        assertEquals(resp("SET", "s", "v", "PXAT", Long.toString(deadline))
                + resp("SET", "k", "v")
                + resp("PEXPIREAT", "k", Long.toString(deadline))
                + resp("DEL", "k"), read("t.aof"));
    }

    @Test
    void anExpiredKeyIsLoggedAsADelete() throws IOException {
        Aof aof = aof("e.aof");
        Eval eval = new Eval(store, clock, aof);
        run(eval, "SET", "s", "v", "EX", "1");
        clock.advanceMillis(2_000);
        run(eval, "GET", "s");
        aof.flush();
        assertTrue(read("e.aof").endsWith(resp("DEL", "s")));
    }

    @Test
    void aTransactionIsLoggedInsideMultiExec() throws IOException {
        Aof aof = aof("m.aof");
        Eval eval = new Eval(store, clock, aof);
        Transaction client = new Transaction();
        eval.evalAndRespond(new RedisCmd("MULTI", List.of()), client);
        eval.evalAndRespond(new RedisCmd("SET", List.of("a", "1")), client);
        eval.evalAndRespond(new RedisCmd("GET", List.of("a")), client);
        eval.evalAndRespond(new RedisCmd("INCR", List.of("a")), client);
        eval.evalAndRespond(new RedisCmd("EXEC", List.of()), client);
        aof.flush();
        assertEquals(resp("MULTI") + resp("SET", "a", "1") + resp("INCR", "a") + resp("EXEC"), read("m.aof"));
    }

    @Test
    void everysecFsyncsAtMostOncePerSecond() throws IOException {
        Aof aof = aof("f.aof");
        Eval eval = new Eval(store, clock, aof);
        run(eval, "SET", "a", "1");
        aof.tick(store);
        assertEquals(1, fsyncs.size());

        run(eval, "SET", "b", "2");
        now.addAndGet(500);
        aof.tick(store);
        assertEquals(1, fsyncs.size());

        fsyncs.get(0).run();
        now.addAndGet(500);
        aof.tick(store);
        assertEquals(2, fsyncs.size());
    }

    @Test
    void alwaysFsyncsBeforeReturning() throws IOException {
        Aof aof = aof("a.aof");
        aof.setFsyncPolicy(Aof.FsyncPolicy.ALWAYS);
        Eval eval = new Eval(store, clock, aof);
        run(eval, "SET", "a", "1");
        aof.tick(store);
        assertTrue(fsyncs.isEmpty());
        assertEquals(resp("SET", "a", "1"), read("a.aof"));
    }

    @Test
    void theFileIsRewrittenOnceItDoublesPastTheMinimumSize() throws IOException {
        Aof aof = new Aof(dir.resolve("auto.aof"), Runnable::run, Runnable::run, now::get);
        aof.setAutoRewriteMinBytes(1_000);
        Eval eval = new Eval(store, clock, aof);
        for (int i = 0; i < 100; i++) {
            run(eval, "SET", "same", "value-" + i);
            aof.tick(store);
        }
        long size = Files.size(dir.resolve("auto.aof"));
        assertTrue(size < 1_000, "rewritten down to " + size);
        assertTrue(read("auto.aof").contains("value-99"));
        assertFalse(read("auto.aof").contains("value-0\r\n"));
    }

    private Aof aof(String name) {
        return new Aof(dir.resolve(name), Runnable::run, fsyncs::add, now::get);
    }

    private String read(String name) throws IOException {
        return Files.readString(dir.resolve(name), ISO_8859_1);
    }

    private static String resp(String... words) {
        return new String(Resp.encodeArray(List.of(words)), ISO_8859_1);
    }

    private static void run(Eval eval, String cmd, String... args) {
        eval.evalAndRespond(new RedisCmd(cmd, List.of(args)));
    }
}
