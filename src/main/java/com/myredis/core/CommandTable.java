package com.myredis.core;

import java.util.Map;

final class CommandTable {

    private static final Map<String, Integer> ARITY = Map.ofEntries(
            Map.entry("PING", -1),
            Map.entry("ECHO", 2),
            Map.entry("SET", -3),
            Map.entry("GET", 2),
            Map.entry("TTL", 2),
            Map.entry("DEL", -2),
            Map.entry("EXPIRE", 3),
            Map.entry("BGREWRITEAOF", 1),
            Map.entry("INCR", 2),
            Map.entry("OBJECT", -2),
            Map.entry("INFO", -1),
            Map.entry("CLIENT", -2),
            Map.entry("LATENCY", -2),
            Map.entry("DEBUG", -2),
            Map.entry("PEXPIREAT", 3),
            Map.entry("LPUSH", -3),
            Map.entry("RPUSH", -3),
            Map.entry("LPOP", -2),
            Map.entry("RPOP", -2),
            Map.entry("LLEN", 2),
            Map.entry("LRANGE", 4),
            Map.entry("MULTI", 1),
            Map.entry("EXEC", 1),
            Map.entry("DISCARD", 1));

    private CommandTable() {}

    static boolean exists(String command) {
        return ARITY.containsKey(command);
    }

    static boolean hasValidArity(RedisCmd cmd) {
        int arity = ARITY.get(cmd.cmd());
        int words = cmd.args().size() + 1;
        return arity > 0 ? words == arity : words >= -arity;
    }
}
