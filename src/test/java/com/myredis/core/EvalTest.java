package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.InstantSource;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

class EvalTest {

    private final ManualClock clock = new ManualClock();
    private final Eval eval = new Eval(new Store(), clock);

    @Test
    void pingWithoutArgsRepliesPong() {
        assertEquals("+PONG\r\n", eval("PING"));
    }

    @Test
    void pingWithOneArgEchoesItAsBulkString() {
        assertEquals("$5\r\nhello\r\n", eval("PING", "hello"));
    }

    @Test
    void pingWithTooManyArgsRepliesError() {
        assertEquals("-ERR wrong number of arguments for 'ping' command\r\n", eval("PING", "a", "b"));
    }

    @Test
    void unknownCommandRepliesError() {
        assertEquals("-ERR unknown command 'FOO'\r\n", eval("FOO"));
    }

    @Test
    void setThenGetReturnsValue() {
        assertEquals("+OK\r\n", eval("SET", "k", "hello"));
        assertEquals("$5\r\nhello\r\n", eval("GET", "k"));
    }

    @Test
    void setOverwritesExistingValue() {
        eval("SET", "k", "old");
        eval("SET", "k", "new");
        assertEquals("$3\r\nnew\r\n", eval("GET", "k"));
    }

    @Test
    void getMissingKeyRepliesNil() {
        assertEquals("$-1\r\n", eval("GET", "nope"));
    }

    @Test
    void keyWithExpiryDisappearsOnceItExpires() {
        eval("SET", "k", "v", "ex", "10");
        clock.advanceMillis(9_999);
        assertEquals("$1\r\nv\r\n", eval("GET", "k"));
        clock.advanceMillis(1);
        assertEquals("$-1\r\n", eval("GET", "k"));
        assertEquals(":-2\r\n", eval("TTL", "k"));
    }

    @Test
    void setWithoutExClearsPreviousExpiry() {
        eval("SET", "k", "v", "EX", "10");
        eval("SET", "k", "v");
        assertEquals(":-1\r\n", eval("TTL", "k"));
    }

    @Test
    void ttlReportsRemainingSeconds() {
        eval("SET", "k", "v", "EX", "10");
        assertEquals(":10\r\n", eval("TTL", "k"));
        clock.advanceMillis(3_000);
        assertEquals(":7\r\n", eval("TTL", "k"));
    }

    @Test
    void ttlForKeyWithoutExpiryIsMinusOne() {
        eval("SET", "k", "v");
        assertEquals(":-1\r\n", eval("TTL", "k"));
    }

    @Test
    void ttlForMissingKeyIsMinusTwo() {
        assertEquals(":-2\r\n", eval("TTL", "nope"));
    }

    @Test
    void setWithMissingArgsRepliesError() {
        assertEquals("-ERR wrong number of arguments for 'set' command\r\n", eval("SET", "k"));
    }

    @Test
    void setWithExButNoSecondsIsSyntaxError() {
        assertEquals("-ERR syntax error\r\n", eval("SET", "k", "v", "EX"));
    }

    @Test
    void setWithUnknownOptionIsSyntaxError() {
        assertEquals("-ERR syntax error\r\n", eval("SET", "k", "v", "ZZ", "1"));
    }

    @Test
    void setWithNonNumericSecondsRepliesError() {
        assertEquals("-ERR value is not an integer or out of range\r\n", eval("SET", "k", "v", "EX", "ten"));
    }

    @Test
    void setWithNonPositiveSecondsRepliesError() {
        assertEquals("-ERR invalid expire time in 'set' command\r\n", eval("SET", "k", "v", "EX", "0"));
        assertEquals("$-1\r\n", eval("GET", "k"));
    }

    @Test
    void getAndTtlRejectWrongArgCount() {
        assertEquals("-ERR wrong number of arguments for 'get' command\r\n", eval("GET"));
        assertEquals("-ERR wrong number of arguments for 'ttl' command\r\n", eval("TTL", "a", "b"));
    }

    private String eval(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), UTF_8);
    }

    private static final class ManualClock implements InstantSource {

        private long nowMillis = 1_000_000;

        void advanceMillis(long millis) {
            nowMillis += millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(nowMillis);
        }

        @Override
        public long millis() {
            return nowMillis;
        }
    }
}
