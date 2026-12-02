package com.myredis.core;

import java.util.List;

public final class Eval {

    private Eval() {}

    public static byte[] evalAndRespond(RedisCmd cmd) {
        return switch (cmd.cmd()) {
            case "PING" -> evalPing(cmd.args());
            default -> Resp.encodeError("ERR unknown command '" + cmd.cmd() + "'");
        };
    }

    private static byte[] evalPing(List<String> args) {
        if (args.size() >= 2) {
            return Resp.encodeError("ERR wrong number of arguments for 'ping' command");
        }
        if (args.isEmpty()) {
            return Resp.encode("PONG", true);
        }
        return Resp.encode(args.get(0), false);
    }
}
