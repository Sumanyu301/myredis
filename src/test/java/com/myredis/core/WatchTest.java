package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class WatchTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("watch.aof"), Runnable::run));
    private final Transaction alice = new Transaction();
    private final Transaction bob = new Transaction();

    @Test
    void execIsCancelledWhenAnotherClientChangesAWatchedKey() {
        run(alice, "SET", "balance", "100");
        assertEquals("+OK\r\n", run(alice, "WATCH", "balance"));
        run(alice, "GET", "balance");
        run(alice, "MULTI");
        assertEquals("+QUEUED\r\n", run(alice, "SET", "balance", "90"));

        run(bob, "SET", "balance", "50");

        assertEquals("*-1\r\n", run(alice, "EXEC"));
        assertEquals("$2\r\n50\r\n", run(alice, "GET", "balance"));
    }

    @Test
    void execRunsWhenNobodyTouchedTheKey() {
        run(alice, "SET", "balance", "100");
        run(alice, "WATCH", "balance");
        run(bob, "SET", "other", "x");
        run(bob, "GET", "balance");
        run(alice, "MULTI");
        run(alice, "SET", "balance", "90");
        assertEquals("*1\r\n+OK\r\n", run(alice, "EXEC"));
    }

    @Test
    void creatingAWatchedMissingKeyCountsAsAChange() {
        run(alice, "WATCH", "lock");
        run(bob, "SET", "lock", "bob");
        run(alice, "MULTI");
        run(alice, "SET", "lock", "alice");
        assertEquals("*-1\r\n", run(alice, "EXEC"));
    }

    @Test
    void aKeyThatExpiresAfterWatchCountsAsAChange() {
        run(alice, "SET", "session", "s", "EX", "5");
        run(alice, "WATCH", "session");
        clock.advanceMillis(6_000);
        run(alice, "MULTI");
        run(alice, "SET", "session", "renewed");
        assertEquals("*-1\r\n", run(alice, "EXEC"));
    }

    @Test
    void aFailedWriteDoesNotCountAsAChange() {
        run(alice, "SET", "s", "text");
        run(alice, "WATCH", "s");
        assertEquals('-', run(bob, "LPUSH", "s", "x").charAt(0));
        run(alice, "MULTI");
        run(alice, "GET", "s");
        assertEquals("*1\r\n$4\r\ntext\r\n", run(alice, "EXEC"));
    }

    @Test
    void unwatchForgetsEverything() {
        run(alice, "WATCH", "k");
        run(bob, "SET", "k", "1");
        run(alice, "UNWATCH");
        run(alice, "MULTI");
        run(alice, "SET", "k", "2");
        assertEquals("*1\r\n+OK\r\n", run(alice, "EXEC"));
    }

    @Test
    void watchInsideMultiIsAnErrorButTheTransactionGoesOn() {
        run(alice, "MULTI");
        assertEquals("-ERR WATCH inside MULTI is not allowed\r\n", run(alice, "WATCH", "k"));
        run(alice, "SET", "k", "v");
        assertEquals("*1\r\n+OK\r\n", run(alice, "EXEC"));
    }

    @Test
    void execDiscardAndDisconnectAllReleaseTheWatches() {
        run(alice, "WATCH", "a", "b");
        assertEquals(2, store.watchedKeyCount());
        run(alice, "MULTI");
        run(alice, "EXEC");
        assertEquals(0, store.watchedKeyCount());

        run(alice, "WATCH", "a");
        run(alice, "MULTI");
        run(alice, "DISCARD");
        assertEquals(0, store.watchedKeyCount());

        run(bob, "WATCH", "c");
        eval.forget(bob);
        assertEquals(0, store.watchedKeyCount());
    }

    @Test
    void evictingAWatchedKeyCountsAsAChange() {
        Store tiny = new Store(clock, new Random(1), 1, EvictionPolicy.ALLKEYS_RANDOM, 1.0);
        Eval small = new Eval(tiny, clock, new Aof(aofDir.resolve("tiny.aof"), Runnable::run));
        small.evalAndRespond(new RedisCmd("SET", List.of("k", "v")), alice);
        small.evalAndRespond(new RedisCmd("WATCH", List.of("k")), alice);
        small.evalAndRespond(new RedisCmd("SET", List.of("other", "v")), bob);
        small.evalAndRespond(new RedisCmd("MULTI", List.of()), alice);
        small.evalAndRespond(new RedisCmd("SET", List.of("k", "2")), alice);
        assertEquals("*-1\r\n", new String(small.evalAndRespond(new RedisCmd("EXEC", List.of()), alice), ISO_8859_1));
    }

    private String run(Transaction client, String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args)), client), ISO_8859_1);
    }
}
