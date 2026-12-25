package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class Eval {

    private static final long TTL_KEY_MISSING = -2;
    private static final long TTL_NO_EXPIRY = -1;

    private final Store store;
    private final InstantSource clock;
    private final Aof aof;
    private final int listMaxListpackBytes;

    public Eval(Store store, InstantSource clock, Aof aof) {
        this(store, clock, aof, RedisList.DEFAULT_MAX_LISTPACK_BYTES);
    }

    public Eval(Store store, InstantSource clock, Aof aof, int listMaxListpackBytes) {
        this.store = store;
        this.clock = clock;
        this.aof = aof;
        this.listMaxListpackBytes = listMaxListpackBytes;
    }

    public byte[] evalAndRespond(RedisCmd cmd, Transaction transaction) {
        return switch (cmd.cmd()) {
            case "MULTI" -> evalMulti(transaction);
            case "EXEC" -> evalExec(transaction);
            case "DISCARD" -> evalDiscard(transaction);
            default -> transaction.isActive() ? queue(cmd, transaction) : evalAndRespond(cmd);
        };
    }

    private byte[] evalMulti(Transaction transaction) {
        if (transaction.isActive()) {
            return Resp.encodeError("ERR MULTI calls can not be nested");
        }
        transaction.begin();
        return Resp.encode("OK", true);
    }

    private byte[] queue(RedisCmd cmd, Transaction transaction) {
        if (!CommandTable.exists(cmd.cmd())) {
            transaction.abort();
            return unknownCommand(cmd);
        }
        if (!CommandTable.hasValidArity(cmd)) {
            transaction.abort();
            return wrongNumberOfArguments(cmd.cmd().toLowerCase(Locale.ROOT));
        }
        transaction.queue(cmd);
        return Resp.encode("QUEUED", true);
    }

    private byte[] evalExec(Transaction transaction) {
        if (!transaction.isActive()) {
            return Resp.encodeError("ERR EXEC without MULTI");
        }
        boolean aborted = transaction.isAborted();
        List<RedisCmd> queued = transaction.queued();
        transaction.reset();
        if (aborted) {
            return Resp.encodeError("EXECABORT Transaction discarded because of previous errors.");
        }
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        replies.writeBytes(("*" + queued.size() + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        for (RedisCmd cmd : queued) {
            replies.writeBytes(evalAndRespond(cmd));
        }
        return replies.toByteArray();
    }

    private byte[] evalDiscard(Transaction transaction) {
        if (!transaction.isActive()) {
            return Resp.encodeError("ERR DISCARD without MULTI");
        }
        transaction.reset();
        return Resp.encode("OK", true);
    }

    public byte[] evalAndRespond(RedisCmd cmd) {
        return switch (cmd.cmd()) {
            case "PING" -> evalPing(cmd.args());
            case "ECHO" -> evalEcho(cmd.args());
            case "SET" -> evalSet(cmd.args());
            case "GET" -> evalGet(cmd.args());
            case "TTL" -> evalTtl(cmd.args());
            case "DEL" -> evalDel(cmd.args());
            case "EXPIRE" -> evalExpire(cmd.args());
            case "BGREWRITEAOF" -> evalBgRewriteAof();
            case "INCR" -> evalIncr(cmd.args());
            case "OBJECT" -> evalObject(cmd.args());
            case "PEXPIREAT" -> evalPexpireAt(cmd.args());
            case "LPUSH" -> evalPush(cmd.args(), true);
            case "RPUSH" -> evalPush(cmd.args(), false);
            case "LPOP" -> evalPop(cmd.args(), true);
            case "RPOP" -> evalPop(cmd.args(), false);
            case "LLEN" -> evalLlen(cmd.args());
            case "LRANGE" -> evalLrange(cmd.args());
            case "INFO" -> evalInfo();
            case "CLIENT" -> Resp.encode("OK", true);
            case "LATENCY" -> Resp.encodeArray(List.of());
            case "DEBUG" -> evalDebug(cmd.args());
            default -> unknownCommand(cmd);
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

    private byte[] evalEcho(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("echo");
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
            String option = args.get(i).toUpperCase(Locale.ROOT);
            if (!(option.equals("EX") || option.equals("PXAT")) || i + 1 >= args.size()) {
                return Resp.encodeError("ERR syntax error");
            }
            long amount;
            try {
                amount = Long.parseLong(args.get(i + 1));
            } catch (NumberFormatException e) {
                return notAnInteger();
            }
            try {
                if (amount <= 0) {
                    throw new ArithmeticException();
                }
                expiresAtMillis = option.equals("EX") ? deadlineAfterSeconds(amount) : amount;
            } catch (ArithmeticException e) {
                return invalidExpireTime("set");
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
        if (object == null) {
            return Resp.encodeNil();
        }
        if (object.isList()) {
            return wrongType();
        }
        return Resp.encode(object.value(), false);
    }

    private byte[] evalTtl(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("ttl");
        }
        RedisObject object = store.peek(args.get(0));
        if (object == null) {
            return Resp.encodeInteger(TTL_KEY_MISSING);
        }
        if (!object.hasExpiry()) {
            return Resp.encodeInteger(TTL_NO_EXPIRY);
        }
        long remainingMillis = object.expiresAtMillis() - clock.millis();
        return Resp.encodeInteger((remainingMillis + 500) / 1000);
    }

    private byte[] evalDel(List<String> args) {
        if (args.isEmpty()) {
            return wrongNumberOfArguments("del");
        }
        long deleted = 0;
        for (String key : args) {
            if (store.delete(key)) {
                deleted++;
            }
        }
        return Resp.encodeInteger(deleted);
    }

    private byte[] evalExpire(List<String> args) {
        if (args.size() != 2) {
            return wrongNumberOfArguments("expire");
        }
        String key = args.get(0);
        long seconds;
        try {
            seconds = Long.parseLong(args.get(1));
        } catch (NumberFormatException e) {
            return notAnInteger();
        }
        RedisObject object = store.get(key);
        if (object == null) {
            return Resp.encodeInteger(0);
        }
        if (seconds <= 0) {
            store.delete(key);
            return Resp.encodeInteger(1);
        }
        long expiresAtMillis;
        try {
            expiresAtMillis = deadlineAfterSeconds(seconds);
        } catch (ArithmeticException e) {
            return invalidExpireTime("expire");
        }
        store.put(key, object.withExpiry(expiresAtMillis));
        return Resp.encodeInteger(1);
    }

    private byte[] evalBgRewriteAof() {
        try {
            aof.rewrite(store);
            return Resp.encode("OK", true);
        } catch (IOException e) {
            return Resp.encodeError("ERR AOF rewrite failed: " + e.getMessage());
        }
    }

    private byte[] evalIncr(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("incr");
        }
        String key = args.get(0);
        RedisObject object = store.get(key);
        if (object == null) {
            object = new RedisObject("0", RedisObject.NO_EXPIRY);
        }
        if (object.type() != TypeEncoding.TYPE_STRING) {
            return wrongType();
        }
        if (object.encoding() != TypeEncoding.ENCODING_INT) {
            return notAnInteger();
        }
        long incremented;
        try {
            incremented = Math.incrementExact(Long.parseLong(object.value()));
        } catch (ArithmeticException e) {
            return Resp.encodeError("ERR increment or decrement would overflow");
        }
        store.put(key, new RedisObject(Long.toString(incremented), object.expiresAtMillis()));
        return Resp.encodeInteger(incremented);
    }

    private byte[] evalObject(List<String> args) {
        if (args.isEmpty()) {
            return wrongNumberOfArguments("object");
        }
        String subcommand = args.get(0).toUpperCase(Locale.ROOT);
        if (!subcommand.equals("ENCODING") && !subcommand.equals("IDLETIME")) {
            return Resp.encodeError("ERR unknown subcommand '" + args.get(0) + "'. Try OBJECT HELP.");
        }
        if (args.size() != 2) {
            return wrongNumberOfArguments("object|" + subcommand.toLowerCase(Locale.ROOT));
        }
        String key = args.get(1);
        RedisObject object = store.peek(key);
        if (object == null) {
            return Resp.encodeNil();
        }
        if (subcommand.equals("IDLETIME")) {
            return Resp.encodeInteger(store.idleSeconds(key));
        }
        return Resp.encode(TypeEncoding.encodingName(object.typeEncoding()), false);
    }

    private byte[] evalInfo() {
        StringBuilder info = new StringBuilder("# Keyspace\r\n");
        if (store.size() > 0) {
            info.append("db0:keys=").append(store.size())
                    .append(",expires=").append(store.expiringKeyCount())
                    .append(",avg_ttl=0\r\n");
        }
        return Resp.encode(info.toString(), false);
    }

    private byte[] evalDebug(List<String> args) {
        if (args.isEmpty()) {
            return wrongNumberOfArguments("debug");
        }
        if (!args.get(0).equalsIgnoreCase("SLEEP")) {
            return Resp.encodeError("ERR unknown subcommand '" + args.get(0) + "'. Try DEBUG HELP.");
        }
        if (args.size() != 2) {
            return wrongNumberOfArguments("debug|sleep");
        }
        double seconds;
        try {
            seconds = Double.parseDouble(args.get(1));
        } catch (NumberFormatException e) {
            return Resp.encodeError("ERR value is not a valid float");
        }
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Resp.encode("OK", true);
    }

    private byte[] evalPexpireAt(List<String> args) {
        if (args.size() != 2) {
            return wrongNumberOfArguments("pexpireat");
        }
        long deadline;
        try {
            deadline = Long.parseLong(args.get(1));
        } catch (NumberFormatException e) {
            return notAnInteger();
        }
        String key = args.get(0);
        RedisObject object = store.get(key);
        if (object == null) {
            return Resp.encodeInteger(0);
        }
        if (deadline <= clock.millis()) {
            store.delete(key);
        } else {
            store.put(key, object.withExpiry(deadline));
        }
        return Resp.encodeInteger(1);
    }

    private byte[] evalPush(List<String> args, boolean head) {
        if (args.size() < 2) {
            return wrongNumberOfArguments(head ? "lpush" : "rpush");
        }
        String key = args.get(0);
        RedisObject object = store.get(key);
        if (object != null && !object.isList()) {
            return wrongType();
        }
        if (object == null) {
            object = RedisObject.ofList(new RedisList(listMaxListpackBytes), RedisObject.NO_EXPIRY);
            store.put(key, object);
        }
        RedisList list = object.list();
        for (String value : args.subList(1, args.size())) {
            if (head) {
                list.pushHead(value);
            } else {
                list.pushTail(value);
            }
        }
        return Resp.encodeInteger(list.size());
    }

    private byte[] evalPop(List<String> args, boolean head) {
        String name = head ? "lpop" : "rpop";
        if (args.isEmpty() || args.size() > 2) {
            return wrongNumberOfArguments(name);
        }
        boolean withCount = args.size() == 2;
        long count = 1;
        if (withCount) {
            try {
                count = Long.parseLong(args.get(1));
            } catch (NumberFormatException e) {
                return Resp.encodeError("ERR value is out of range, must be positive");
            }
            if (count < 0) {
                return Resp.encodeError("ERR value is out of range, must be positive");
            }
        }
        String key = args.get(0);
        RedisObject object = store.get(key);
        if (object == null) {
            return withCount ? Resp.encodeNilArray() : Resp.encodeNil();
        }
        if (!object.isList()) {
            return wrongType();
        }
        RedisList list = object.list();
        List<String> popped = new ArrayList<>();
        while (popped.size() < count && list.size() > 0) {
            popped.add(head ? list.popHead() : list.popTail());
        }
        if (list.size() == 0) {
            store.delete(key);
        }
        return withCount ? Resp.encodeArray(popped) : Resp.encode(popped.get(0), false);
    }

    private byte[] evalLlen(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("llen");
        }
        RedisObject object = store.get(args.get(0));
        if (object == null) {
            return Resp.encodeInteger(0);
        }
        if (!object.isList()) {
            return wrongType();
        }
        return Resp.encodeInteger(object.list().size());
    }

    private byte[] evalLrange(List<String> args) {
        if (args.size() != 3) {
            return wrongNumberOfArguments("lrange");
        }
        long start;
        long stop;
        try {
            start = Long.parseLong(args.get(1));
            stop = Long.parseLong(args.get(2));
        } catch (NumberFormatException e) {
            return notAnInteger();
        }
        RedisObject object = store.get(args.get(0));
        if (object == null) {
            return Resp.encodeArray(List.of());
        }
        if (!object.isList()) {
            return wrongType();
        }
        return Resp.encodeArray(object.list().range(start, stop));
    }

    private long deadlineAfterSeconds(long seconds) {
        return Math.addExact(clock.millis(), Math.multiplyExact(seconds, 1000));
    }

    private static byte[] wrongType() {
        return Resp.encodeError("WRONGTYPE Operation against a key holding the wrong kind of value");
    }

    private static byte[] unknownCommand(RedisCmd cmd) {
        return Resp.encodeError("ERR unknown command '" + cmd.cmd() + "'");
    }

    private static byte[] wrongNumberOfArguments(String command) {
        return Resp.encodeError("ERR wrong number of arguments for '" + command + "' command");
    }

    private static byte[] notAnInteger() {
        return Resp.encodeError("ERR value is not an integer or out of range");
    }

    private static byte[] invalidExpireTime(String command) {
        return Resp.encodeError("ERR invalid expire time in '" + command + "' command");
    }
}
