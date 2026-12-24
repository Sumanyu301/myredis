package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TransactionTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Eval eval = new Eval(
            new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40),
            clock, new Aof(aofDir.resolve("txn.aof")));
    private final Transaction alice = new Transaction();
    private final Transaction bob = new Transaction();

    @Test
    void commandsAreQueuedThenRunTogetherOnExec() {
        assertEquals("+OK\r\n", run(alice, "MULTI"));
        assertEquals("+QUEUED\r\n", run(alice, "SET", "a", "1"));
        assertEquals("+QUEUED\r\n", run(alice, "INCR", "a"));
        assertEquals("$-1\r\n", run(bob, "GET", "a"));

        assertEquals("*2\r\n+OK\r\n:2\r\n", run(alice, "EXEC"));
        assertEquals("$1\r\n2\r\n", run(bob, "GET", "a"));
    }

    @Test
    void discardThrowsTheQueueAway() {
        run(alice, "MULTI");
        run(alice, "SET", "a", "1");

        assertEquals("+OK\r\n", run(alice, "DISCARD"));
        assertEquals("$-1\r\n", run(alice, "GET", "a"));
    }

    @Test
    void aFailingCommandDoesNotRollBackTheOthers() {
        run(alice, "SET", "name", "hello");
        run(alice, "MULTI");
        run(alice, "SET", "a", "1");
        run(alice, "INCR", "name");
        run(alice, "SET", "b", "2");

        assertEquals("*3\r\n+OK\r\n-ERR value is not an integer or out of range\r\n+OK\r\n", run(alice, "EXEC"));
        assertEquals("$1\r\n2\r\n", run(alice, "GET", "b"));
    }

    @Test
    void aMistakeWhileQueuingAbortsTheWholeTransaction() {
        run(alice, "MULTI");
        run(alice, "SET", "a", "1");
        assertEquals("-ERR unknown command 'NOPE'\r\n", run(alice, "NOPE"));
        assertEquals("-ERR wrong number of arguments for 'get' command\r\n", run(alice, "GET"));

        assertEquals("-EXECABORT Transaction discarded because of previous errors.\r\n", run(alice, "EXEC"));
        assertEquals("$-1\r\n", run(alice, "GET", "a"));
    }

    @Test
    void execAndDiscardNeedAMultiAndMultiCannotNest() {
        assertEquals("-ERR EXEC without MULTI\r\n", run(alice, "EXEC"));
        assertEquals("-ERR DISCARD without MULTI\r\n", run(alice, "DISCARD"));

        run(alice, "MULTI");
        assertEquals("-ERR MULTI calls can not be nested\r\n", run(alice, "MULTI"));
        assertEquals("*0\r\n", run(alice, "EXEC"));
    }

    @Test
    void afterExecTheClientIsBackToNormal() {
        run(alice, "MULTI");
        run(alice, "EXEC");

        assertEquals("+OK\r\n", run(alice, "SET", "a", "1"));
    }

    private String run(Transaction transaction, String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args)), transaction), UTF_8);
    }
}
