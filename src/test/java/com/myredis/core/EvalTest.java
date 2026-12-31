package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

class EvalTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Eval eval = new Eval(new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_RANDOM, 0.40), clock, new Aof(aofDir.resolve("eval.aof")));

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
    void echoRepliesWithItsArgument() {
        assertEquals("$5\r\nhello\r\n", eval("ECHO", "hello"));
        assertEquals("-ERR wrong number of arguments for 'echo' command\r\n", eval("ECHO"));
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

    @Test
    void delRemovesKeysAndCountsOnlyExistingOnes() {
        eval("SET", "a", "1");
        eval("SET", "b", "2");
        assertEquals(":2\r\n", eval("DEL", "a", "b", "missing"));
        assertEquals("$-1\r\n", eval("GET", "a"));
    }

    @Test
    void delWithoutKeysRepliesError() {
        assertEquals("-ERR wrong number of arguments for 'del' command\r\n", eval("DEL"));
    }

    @Test
    void expireSetsATimeoutOnAnExistingKey() {
        eval("SET", "k", "v");
        assertEquals(":1\r\n", eval("EXPIRE", "k", "5"));
        assertEquals(":5\r\n", eval("TTL", "k"));
        clock.advanceMillis(5_000);
        assertEquals("$-1\r\n", eval("GET", "k"));
    }

    @Test
    void expireOnMissingKeyRepliesZero() {
        assertEquals(":0\r\n", eval("EXPIRE", "nope", "5"));
    }

    @Test
    void expireWithNonPositiveSecondsDeletesTheKey() {
        eval("SET", "k", "v");
        assertEquals(":1\r\n", eval("EXPIRE", "k", "0"));
        assertEquals(":-2\r\n", eval("TTL", "k"));
    }

    @Test
    void expireRejectsBadInput() {
        assertEquals("-ERR wrong number of arguments for 'expire' command\r\n", eval("EXPIRE", "k"));
        assertEquals("-ERR value is not an integer or out of range\r\n", eval("EXPIRE", "k", "soon"));
    }

    @Test
    void setWithPxatExpiresAtThatAbsoluteMillisecond() {
        assertEquals("+OK\r\n", eval("SET", "k", "v", "PXAT", Long.toString(clock.millis() + 3_000)));
        assertEquals(":3\r\n", eval("TTL", "k"));

        clock.advanceMillis(3_000);
        assertEquals("$-1\r\n", eval("GET", "k"));
    }

    @Test
    void bgRewriteAofRepliesThatItStarted() {
        eval("SET", "k", "v");
        assertEquals("+Background append only file rewriting started\r\n", eval("BGREWRITEAOF"));
    }

    @Test
    void objectEncodingDependsOnTheValue() {
        eval("SET", "number", "12345");
        eval("SET", "short", "hello");
        eval("SET", "long", "x".repeat(45));
        eval("SET", "edge", "x".repeat(44));
        assertEquals("$3\r\nint\r\n", eval("OBJECT", "ENCODING", "number"));
        assertEquals("$6\r\nembstr\r\n", eval("OBJECT", "ENCODING", "short"));
        assertEquals("$3\r\nraw\r\n", eval("OBJECT", "ENCODING", "long"));
        assertEquals("$6\r\nembstr\r\n", eval("OBJECT", "ENCODING", "edge"));
    }

    @Test
    void onlyCanonicalNumbersGetTheIntEncoding() {
        eval("SET", "zeros", "007");
        eval("SET", "plus", "+5");
        eval("SET", "negative", "-42");
        eval("SET", "huge", "99999999999999999999");
        assertEquals("$6\r\nembstr\r\n", eval("OBJECT", "ENCODING", "zeros"));
        assertEquals("$6\r\nembstr\r\n", eval("OBJECT", "ENCODING", "plus"));
        assertEquals("$3\r\nint\r\n", eval("OBJECT", "ENCODING", "negative"));
        assertEquals("$6\r\nembstr\r\n", eval("OBJECT", "ENCODING", "huge"));
    }

    @Test
    void objectEncodingOfMissingKeyIsNilAndBadSubcommandErrors() {
        assertEquals("$-1\r\n", eval("OBJECT", "ENCODING", "missing"));
        assertEquals("-ERR unknown subcommand 'NOPE'. Try OBJECT HELP.\r\n", eval("OBJECT", "NOPE", "k"));
        assertEquals("-ERR wrong number of arguments for 'object' command\r\n", eval("OBJECT"));
    }

    @Test
    void incrAddsOneAndRepliesWithTheNewNumber() {
        eval("SET", "counter", "41");
        assertEquals(":42\r\n", eval("INCR", "counter"));
        assertEquals("$2\r\n42\r\n", eval("GET", "counter"));
    }

    @Test
    void incrOnMissingKeyStartsFromZero() {
        assertEquals(":1\r\n", eval("INCR", "fresh"));
        assertEquals("$3\r\nint\r\n", eval("OBJECT", "ENCODING", "fresh"));
    }

    @Test
    void incrRejectsValuesThatAreNotIntegers() {
        eval("SET", "name", "hello");
        eval("SET", "padded", "007");
        assertEquals("-ERR value is not an integer or out of range\r\n", eval("INCR", "name"));
        assertEquals("-ERR value is not an integer or out of range\r\n", eval("INCR", "padded"));
        assertEquals("-ERR wrong number of arguments for 'incr' command\r\n", eval("INCR"));
    }

    @Test
    void incrRefusesToOverflow() {
        eval("SET", "max", Long.toString(Long.MAX_VALUE));
        assertEquals("-ERR increment or decrement would overflow\r\n", eval("INCR", "max"));
    }

    @Test
    void incrKeepsTheExpiry() {
        eval("SET", "counter", "1", "EX", "100");
        eval("INCR", "counter");
        assertEquals(":100\r\n", eval("TTL", "counter"));
    }

    @Test
    void infoOnAnEmptyServerShowsOnlyTheKeyspaceHeader() {
        assertEquals("$12\r\n# Keyspace\r\n\r\n", eval("INFO"));
    }

    @Test
    void infoCountsKeysAndKeysWithExpiry() {
        eval("SET", "a", "1");
        eval("SET", "b", "2", "EX", "100");
        String body = "# Keyspace\r\ndb0:keys=2,expires=1,avg_ttl=0\r\n";
        assertEquals("$" + body.length() + "\r\n" + body + "\r\n", eval("INFO"));
    }

    @Test
    void clientAndLatencyAreStubsForMonitoringTools() {
        assertEquals("+OK\r\n", eval("CLIENT", "SETNAME", "redis_exporter"));
        assertEquals("*0\r\n", eval("LATENCY", "LATEST"));
    }

    @Test
    void objectIdletimeCountsSecondsSinceTheLastRead() {
        eval("SET", "k", "v");
        clock.advanceMillis(7_000);
        assertEquals(":7\r\n", eval("OBJECT", "IDLETIME", "k"));

        eval("TTL", "k");
        assertEquals(":7\r\n", eval("OBJECT", "IDLETIME", "k"));

        eval("GET", "k");
        assertEquals(":0\r\n", eval("OBJECT", "IDLETIME", "k"));
        assertEquals("$-1\r\n", eval("OBJECT", "IDLETIME", "missing"));
    }

    @Test
    void debugSleepBlocksThenRepliesOk() {
        assertEquals("+OK\r\n", eval("DEBUG", "SLEEP", "0"));
        assertEquals("-ERR value is not a valid float\r\n", eval("DEBUG", "SLEEP", "soon"));
        assertEquals("-ERR unknown subcommand 'NAP'. Try DEBUG HELP.\r\n", eval("DEBUG", "NAP"));
    }

    private String eval(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), UTF_8);
    }

}
