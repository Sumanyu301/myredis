package com.myredis.core;

import java.util.List;
import java.util.Map;

final class CommandTable {

    enum Access { READ, WRITE }

    record Spec(int arity, Access access) {}

    private static final Access READ = Access.READ;
    private static final Access WRITE = Access.WRITE;

    private static final Map<String, Spec> COMMANDS = Map.ofEntries(
            Map.entry("PING", new Spec(-1, READ)),
            Map.entry("ECHO", new Spec(2, READ)),
            Map.entry("SET", new Spec(-3, WRITE)),
            Map.entry("GET", new Spec(2, READ)),
            Map.entry("TTL", new Spec(2, READ)),
            Map.entry("DEL", new Spec(-2, WRITE)),
            Map.entry("EXPIRE", new Spec(3, WRITE)),
            Map.entry("BGREWRITEAOF", new Spec(1, READ)),
            Map.entry("INCR", new Spec(2, WRITE)),
            Map.entry("OBJECT", new Spec(-2, READ)),
            Map.entry("INFO", new Spec(-1, READ)),
            Map.entry("CLIENT", new Spec(-2, READ)),
            Map.entry("LATENCY", new Spec(-2, READ)),
            Map.entry("DEBUG", new Spec(-2, READ)),
            Map.entry("PEXPIREAT", new Spec(3, WRITE)),
            Map.entry("LPUSH", new Spec(-3, WRITE)),
            Map.entry("RPUSH", new Spec(-3, WRITE)),
            Map.entry("LPOP", new Spec(-2, WRITE)),
            Map.entry("RPOP", new Spec(-2, WRITE)),
            Map.entry("LLEN", new Spec(2, READ)),
            Map.entry("LRANGE", new Spec(4, READ)),
            Map.entry("SADD", new Spec(-3, WRITE)),
            Map.entry("SREM", new Spec(-3, WRITE)),
            Map.entry("SISMEMBER", new Spec(3, READ)),
            Map.entry("SMEMBERS", new Spec(2, READ)),
            Map.entry("SCARD", new Spec(2, READ)),
            Map.entry("SINTER", new Spec(-2, READ)),
            Map.entry("SUNION", new Spec(-2, READ)),
            Map.entry("SDIFF", new Spec(-2, READ)),
            Map.entry("ZADD", new Spec(-4, WRITE)),
            Map.entry("ZINCRBY", new Spec(4, WRITE)),
            Map.entry("ZREM", new Spec(-3, WRITE)),
            Map.entry("ZSCORE", new Spec(3, READ)),
            Map.entry("ZCARD", new Spec(2, READ)),
            Map.entry("ZRANK", new Spec(3, READ)),
            Map.entry("ZRANGE", new Spec(-4, READ)),
            Map.entry("ZRANGEBYSCORE", new Spec(-4, READ)),
            Map.entry("GEOADD", new Spec(-5, WRITE)),
            Map.entry("GEOPOS", new Spec(-2, READ)),
            Map.entry("GEODIST", new Spec(-4, READ)),
            Map.entry("GEOHASH", new Spec(-2, READ)),
            Map.entry("GEOSEARCH", new Spec(-7, READ)),
            Map.entry("HSET", new Spec(-4, WRITE)),
            Map.entry("HGET", new Spec(3, READ)),
            Map.entry("HDEL", new Spec(-3, WRITE)),
            Map.entry("HEXISTS", new Spec(3, READ)),
            Map.entry("HLEN", new Spec(2, READ)),
            Map.entry("HGETALL", new Spec(2, READ)),
            Map.entry("HKEYS", new Spec(2, READ)),
            Map.entry("HVALS", new Spec(2, READ)),
            Map.entry("HINCRBY", new Spec(4, WRITE)),
            Map.entry("APPEND", new Spec(3, WRITE)),
            Map.entry("STRLEN", new Spec(2, READ)),
            Map.entry("GETRANGE", new Spec(4, READ)),
            Map.entry("PFADD", new Spec(-2, WRITE)),
            Map.entry("PFCOUNT", new Spec(-2, READ)),
            Map.entry("PFMERGE", new Spec(-2, WRITE)),
            Map.entry("PFDEBUG", new Spec(3, READ)),
            Map.entry("CONFIG", new Spec(-2, READ)),
            Map.entry("MULTI", new Spec(1, READ)),
            Map.entry("EXEC", new Spec(1, READ)),
            Map.entry("DISCARD", new Spec(1, READ)),
            Map.entry("SUBSCRIBE", new Spec(-2, READ)),
            Map.entry("UNSUBSCRIBE", new Spec(-1, READ)),
            Map.entry("PSUBSCRIBE", new Spec(-2, READ)),
            Map.entry("PUNSUBSCRIBE", new Spec(-1, READ)),
            Map.entry("PUBLISH", new Spec(3, READ)),
            Map.entry("PUBSUB", new Spec(-2, READ)),
            Map.entry("WATCH", new Spec(-2, READ)),
            Map.entry("TYPE", new Spec(2, READ)),
            Map.entry("EXISTS", new Spec(-2, READ)),
            Map.entry("KEYS", new Spec(2, READ)),
            Map.entry("BF.RESERVE", new Spec(-4, WRITE)),
            Map.entry("BF.ADD", new Spec(3, WRITE)),
            Map.entry("BF.MADD", new Spec(-3, WRITE)),
            Map.entry("BF.EXISTS", new Spec(3, READ)),
            Map.entry("BF.MEXISTS", new Spec(-3, READ)),
            Map.entry("BF.CARD", new Spec(2, READ)),
            Map.entry("BF.INFO", new Spec(-2, READ)),
            Map.entry("BF.SCANDUMP", new Spec(3, READ)),
            Map.entry("BF.LOADCHUNK", new Spec(4, WRITE)),
            Map.entry("UNWATCH", new Spec(1, READ)));

    private CommandTable() {}

    static boolean exists(String command) {
        return COMMANDS.containsKey(command);
    }

    static boolean hasValidArity(RedisCmd cmd) {
        int arity = COMMANDS.get(cmd.cmd()).arity();
        int words = cmd.args().size() + 1;
        return arity > 0 ? words == arity : words >= -arity;
    }

    static boolean isWrite(String command) {
        Spec spec = COMMANDS.get(command);
        return spec != null && spec.access() == WRITE;
    }

    static List<String> modifiedKeys(RedisCmd cmd) {
        if (!isWrite(cmd.cmd()) || cmd.args().isEmpty()) {
            return List.of();
        }
        if (cmd.cmd().equals("DEL")) {
            return cmd.args();
        }
        return List.of(cmd.args().get(0));
    }
}
