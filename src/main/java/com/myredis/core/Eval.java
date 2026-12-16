package com.myredis.core;

import java.time.InstantSource;
import java.util.List;

public final class Eval {

    private static final long TTL_KEY_MISSING = -2;
    private static final long TTL_NO_EXPIRY = -1;

    private final Store store;
    private final InstantSource clock;

    public Eval(Store store, InstantSource clock) {
        this.store = store;
        this.clock = clock;
    }

    public byte[] evalAndRespond(RedisCmd cmd) {
        return switch (cmd.cmd()) {
            case "PING" -> evalPing(cmd.args());
            case "SET" -> evalSet(cmd.args());
            case "GET" -> evalGet(cmd.args());
            case "TTL" -> evalTtl(cmd.args());
            default -> Resp.encodeError("ERR unknown command '" + cmd.cmd() + "'");
        };
    }

    private byte[] evalPing(List<String> args) {
        if (args.size() >= 2) {
            return wrongNumberOfArguments("ping");
        }
        if (args.isEmpty()) {
            return Resp.encode("PONG", true);
        }
        return Resp.encode(args.get(0), false);
    }

    private byte[] evalSet(List<String> args) {
        if (args.size() < 2) {
            return wrongNumberOfArguments("set");
        }
        String key = args.get(0);
        String value = args.get(1);
        long expiresAtMillis = RedisObject.NO_EXPIRY;

        for (int i = 2; i < args.size(); i += 2) {
            if (!args.get(i).equalsIgnoreCase("EX") || i + 1 >= args.size()) {
                return Resp.encodeError("ERR syntax error");
            }
            long seconds;
            try {
                seconds = Long.parseLong(args.get(i + 1));
            } catch (NumberFormatException e) {
                return Resp.encodeError("ERR value is not an integer or out of range");
            }
            try {
                if (seconds <= 0) {
                    throw new ArithmeticException();
                }
                expiresAtMillis = Math.addExact(clock.millis(), Math.multiplyExact(seconds, 1000));
            } catch (ArithmeticException e) {
                return Resp.encodeError("ERR invalid expire time in 'set' command");
            }
        }

        store.put(key, new RedisObject(value, expiresAtMillis));
        return Resp.encode("OK", true);
    }

    private byte[] evalGet(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("get");
        }
        RedisObject object = store.get(args.get(0));
        if (object == null || object.isExpiredAt(clock.millis())) {
            return Resp.encodeNil();
        }
        return Resp.encode(object.value(), false);
    }

    private byte[] evalTtl(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("ttl");
        }
        RedisObject object = store.get(args.get(0));
        long now = clock.millis();
        if (object == null || object.isExpiredAt(now)) {
            return Resp.encodeInteger(TTL_KEY_MISSING);
        }
        if (!object.hasExpiry()) {
            return Resp.encodeInteger(TTL_NO_EXPIRY);
        }
        long remainingMillis = object.expiresAtMillis() - now;
        return Resp.encodeInteger((remainingMillis + 500) / 1000);
    }

    private static byte[] wrongNumberOfArguments(String command) {
        return Resp.encodeError("ERR wrong number of arguments for '" + command + "' command");
    }
}
