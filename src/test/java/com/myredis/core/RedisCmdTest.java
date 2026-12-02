package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RedisCmdTest {

    @Test
    void uppercasesCommandAndKeepsArgsAsSent() {
        assertEquals(new RedisCmd("PING", List.of("Hello")), RedisCmd.fromTokens(List.of("ping", "Hello")));
    }

    @Test
    void commandWithoutArgsHasEmptyArgs() {
        assertEquals(new RedisCmd("PING", List.of()), RedisCmd.fromTokens(List.of("PING")));
    }

    @Test
    void rejectsEmptyCommand() {
        assertThrows(IllegalArgumentException.class, () -> RedisCmd.fromTokens(List.of()));
    }
}
