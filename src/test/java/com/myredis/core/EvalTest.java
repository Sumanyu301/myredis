package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

class EvalTest {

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

    private static String eval(String cmd, String... args) {
        return new String(Eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), UTF_8);
    }
}
