package com.myredis.core;

import java.util.List;
import java.util.Locale;

public record RedisCmd(String cmd, List<String> args) {

    public static RedisCmd fromTokens(List<String> tokens) {
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("empty command");
        }
        String cmd = tokens.get(0).toUpperCase(Locale.ROOT);
        List<String> args = List.copyOf(tokens.subList(1, tokens.size()));
        return new RedisCmd(cmd, args);
    }
}
