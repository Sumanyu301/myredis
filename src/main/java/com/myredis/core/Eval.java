package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;

public final class Eval {

    private static final long TTL_KEY_MISSING = -2;
    private static final long TTL_NO_EXPIRY = -1;
    private static final Set<String> ALLOWED_WHEN_SUBSCRIBED =
            Set.of("SUBSCRIBE", "UNSUBSCRIBE", "PSUBSCRIBE", "PUNSUBSCRIBE", "PING");

    private final Store store;
    private final InstantSource clock;
    private final Aof aof;
    private final int listMaxListpackBytes;
    private final PubSub pubSub = new PubSub();
    private boolean loading;
    private List<List<String>> transactionLog;

    public Eval(Store store, InstantSource clock, Aof aof) {
        this(store, clock, aof, RedisList.DEFAULT_MAX_LISTPACK_BYTES);
    }

    public Eval(Store store, InstantSource clock, Aof aof, int listMaxListpackBytes) {
        this.store = store;
        this.clock = clock;
        this.aof = aof;
        this.listMaxListpackBytes = listMaxListpackBytes;
        store.onExpiredOrEvicted(key -> propagate(List.of("DEL", key)));
    }

    public void setLoading(boolean loading) {
        this.loading = loading;
    }

    public byte[] evalAndRespond(RedisCmd cmd, Transaction transaction) {
        return evalAndRespond(cmd, transaction, Subscriber.discarding());
    }

    public byte[] evalAndRespond(RedisCmd cmd, Transaction transaction, Subscriber subscriber) {
        if (subscriber.isSubscribed() && CommandTable.exists(cmd.cmd())
                && !ALLOWED_WHEN_SUBSCRIBED.contains(cmd.cmd())) {
            return Resp.encodeError("ERR Can't execute '" + cmd.cmd().toLowerCase(Locale.ROOT)
                    + "': only (P|S)SUBSCRIBE / (P|S)UNSUBSCRIBE / PING / QUIT / RESET are allowed in this context");
        }
        return switch (cmd.cmd()) {
            case "MULTI" -> evalMulti(transaction);
            case "EXEC" -> evalExec(transaction, subscriber);
            case "DISCARD" -> evalDiscard(transaction);
            case "WATCH" -> evalWatch(cmd, transaction);
            case "UNWATCH" -> transaction.isActive() ? queue(cmd, transaction) : evalUnwatch(transaction);
            default -> transaction.isActive() ? queue(cmd, transaction) : evalForClient(cmd, subscriber);
        };
    }

    public void forget(Transaction transaction) {
        store.unwatchAll(transaction);
    }

    public void forget(Subscriber subscriber) {
        pubSub.forget(subscriber);
    }

    private byte[] evalForClient(RedisCmd cmd, Subscriber subscriber) {
        if (CommandTable.exists(cmd.cmd()) && !CommandTable.hasValidArity(cmd)) {
            return wrongNumberOfArguments(cmd.cmd().toLowerCase(Locale.ROOT));
        }
        return switch (cmd.cmd()) {
            case "SUBSCRIBE" -> evalSubscribe(cmd.args(), subscriber);
            case "PSUBSCRIBE" -> evalPsubscribe(cmd.args(), subscriber);
            case "UNSUBSCRIBE" -> evalUnsubscribe(cmd.args(), subscriber);
            case "PUNSUBSCRIBE" -> evalPunsubscribe(cmd.args(), subscriber);
            case "PING" -> subscriber.isSubscribed() ? subscribedPing(cmd.args()) : evalAndRespond(cmd);
            default -> evalAndRespond(cmd);
        };
    }

    private byte[] evalSubscribe(List<String> channels, Subscriber subscriber) {
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        for (String channel : channels) {
            pubSub.subscribe(subscriber, channel);
            replies.writeBytes(subscriptionReply("subscribe", channel, subscriber));
        }
        return replies.toByteArray();
    }

    private byte[] evalPsubscribe(List<String> patterns, Subscriber subscriber) {
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        for (String pattern : patterns) {
            pubSub.psubscribe(subscriber, pattern);
            replies.writeBytes(subscriptionReply("psubscribe", pattern, subscriber));
        }
        return replies.toByteArray();
    }

    private byte[] evalUnsubscribe(List<String> channels, Subscriber subscriber) {
        List<String> targets = channels.isEmpty() ? subscriber.channelList() : channels;
        if (targets.isEmpty()) {
            return subscriptionReply("unsubscribe", null, subscriber);
        }
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        for (String channel : targets) {
            pubSub.unsubscribe(subscriber, channel);
            replies.writeBytes(subscriptionReply("unsubscribe", channel, subscriber));
        }
        return replies.toByteArray();
    }

    private byte[] evalPunsubscribe(List<String> patterns, Subscriber subscriber) {
        List<String> targets = patterns.isEmpty() ? subscriber.patternList() : patterns;
        if (targets.isEmpty()) {
            return subscriptionReply("punsubscribe", null, subscriber);
        }
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        for (String pattern : targets) {
            pubSub.punsubscribe(subscriber, pattern);
            replies.writeBytes(subscriptionReply("punsubscribe", pattern, subscriber));
        }
        return replies.toByteArray();
    }

    private static byte[] subscriptionReply(String kind, String name, Subscriber subscriber) {
        ByteArrayOutputStream reply = new ByteArrayOutputStream();
        reply.writeBytes("*3\r\n".getBytes(StandardCharsets.ISO_8859_1));
        reply.writeBytes(Resp.encode(kind, false));
        reply.writeBytes(name == null ? Resp.encodeNil() : Resp.encode(name, false));
        reply.writeBytes(Resp.encodeInteger(subscriber.subscriptionCount()));
        return reply.toByteArray();
    }

    private static byte[] subscribedPing(List<String> args) {
        if (args.size() >= 2) {
            return wrongNumberOfArguments("ping");
        }
        return Resp.encodeArray(List.of("pong", args.isEmpty() ? "" : args.get(0)));
    }

    private byte[] evalPublish(List<String> args) {
        return Resp.encodeInteger(pubSub.publish(args.get(0), args.get(1)));
    }

    private byte[] evalPubsub(List<String> args) {
        String subcommand = args.get(0).toUpperCase(Locale.ROOT);
        return switch (subcommand) {
            case "CHANNELS" -> args.size() > 3
                    ? wrongNumberOfArguments("pubsub|channels")
                    : Resp.encodeArray(pubSub.activeChannels(args.size() == 2 ? args.get(1) : null));
            case "NUMSUB" -> {
                ByteArrayOutputStream reply = new ByteArrayOutputStream();
                reply.writeBytes(("*" + (args.size() - 1) * 2 + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                for (String channel : args.subList(1, args.size())) {
                    reply.writeBytes(Resp.encode(channel, false));
                    reply.writeBytes(Resp.encodeInteger(pubSub.subscriberCount(channel)));
                }
                yield reply.toByteArray();
            }
            case "NUMPAT" -> args.size() != 1
                    ? wrongNumberOfArguments("pubsub|numpat")
                    : Resp.encodeInteger(pubSub.patternCount());
            default -> Resp.encodeError("ERR unknown subcommand '" + args.get(0) + "'. Try PUBSUB HELP.");
        };
    }

    private byte[] evalWatch(RedisCmd cmd, Transaction transaction) {
        if (transaction.isActive()) {
            return Resp.encodeError("ERR WATCH inside MULTI is not allowed");
        }
        if (cmd.args().isEmpty()) {
            return wrongNumberOfArguments("watch");
        }
        for (String key : cmd.args()) {
            store.watch(key, transaction);
        }
        return Resp.encode("OK", true);
    }

    private byte[] evalUnwatch(Transaction transaction) {
        store.unwatchAll(transaction);
        return Resp.encode("OK", true);
    }

    private boolean watchedKeyChanged(Transaction transaction) {
        if (transaction.isDirty()) {
            return true;
        }
        for (String key : transaction.aliveWhenWatched()) {
            if (store.hasExpired(key)) {
                return true;
            }
        }
        return false;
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
        if (cmd.cmd().equals("OBJECT")) {
            byte[] invalid = invalidObjectSubcommand(cmd.args());
            if (invalid != null) {
                transaction.abort();
                return invalid;
            }
        }
        transaction.queue(cmd);
        return Resp.encode("QUEUED", true);
    }

    private byte[] evalExec(Transaction transaction, Subscriber subscriber) {
        if (!transaction.isActive()) {
            return Resp.encodeError("ERR EXEC without MULTI");
        }
        boolean aborted = transaction.isAborted();
        boolean watchedKeyChanged = watchedKeyChanged(transaction);
        List<RedisCmd> queued = transaction.queued();
        transaction.reset();
        store.unwatchAll(transaction);
        if (aborted) {
            return Resp.encodeError("EXECABORT Transaction discarded because of previous errors.");
        }
        if (watchedKeyChanged) {
            return Resp.encodeNilArray();
        }
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        replies.writeBytes(("*" + queued.size() + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        transactionLog = new ArrayList<>();
        try {
            for (RedisCmd cmd : queued) {
                replies.writeBytes(cmd.cmd().equals("UNWATCH") ? Resp.encode("OK", true) : evalForClient(cmd, subscriber));
            }
        } finally {
            List<List<String>> logged = transactionLog;
            transactionLog = null;
            if (logged.size() == 1) {
                propagate(logged.get(0));
            } else if (logged.size() > 1) {
                propagate(List.of("MULTI"));
                logged.forEach(this::propagate);
                propagate(List.of("EXEC"));
            }
        }
        return replies.toByteArray();
    }

    private byte[] evalDiscard(Transaction transaction) {
        if (!transaction.isActive()) {
            return Resp.encodeError("ERR DISCARD without MULTI");
        }
        transaction.reset();
        store.unwatchAll(transaction);
        return Resp.encode("OK", true);
    }

    public byte[] evalAndRespond(RedisCmd cmd) {
        if (CommandTable.exists(cmd.cmd()) && !CommandTable.hasValidArity(cmd)) {
            return wrongNumberOfArguments(cmd.cmd().toLowerCase(Locale.ROOT));
        }
        byte[] reply = dispatch(cmd);
        if (CommandTable.isWrite(cmd.cmd()) && reply.length > 0 && reply[0] != '-') {
            CommandTable.modifiedKeys(cmd).forEach(store::signalModified);
            List<String> logged = forAof(cmd, reply);
            if (logged != null) {
                propagate(logged);
            }
        }
        return reply;
    }

    private List<String> forAof(RedisCmd cmd, byte[] reply) {
        String key = cmd.args().get(0);
        return switch (cmd.cmd()) {
            case "SET" -> {
                RedisObject object = store.peek(key);
                yield object == null || !object.hasExpiry()
                        ? List.of("SET", key, cmd.args().get(1))
                        : List.of("SET", key, cmd.args().get(1), "PXAT", Long.toString(object.expiresAtMillis()));
            }
            case "EXPIRE" -> {
                if (reply[1] == '0') {
                    yield null;
                }
                RedisObject object = store.peek(key);
                yield object == null
                        ? List.of("DEL", key)
                        : List.of("PEXPIREAT", key, Long.toString(object.expiresAtMillis()));
            }
            default -> {
                List<String> words = new ArrayList<>();
                words.add(cmd.cmd());
                words.addAll(cmd.args());
                yield words;
            }
        };
    }

    private void propagate(List<String> command) {
        if (loading) {
            return;
        }
        if (transactionLog != null) {
            transactionLog.add(command);
            return;
        }
        aof.append(command);
    }

    private byte[] dispatch(RedisCmd cmd) {
        return switch (cmd.cmd()) {
            case "PING" -> evalPing(cmd.args());
            case "PUBLISH" -> evalPublish(cmd.args());
            case "PUBSUB" -> evalPubsub(cmd.args());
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
            case "ZADD" -> evalZadd(cmd.args());
            case "ZINCRBY" -> evalZincrby(cmd.args());
            case "ZREM" -> evalZrem(cmd.args());
            case "ZSCORE" -> evalZscore(cmd.args());
            case "ZCARD" -> evalZcard(cmd.args());
            case "ZRANK" -> evalZrank(cmd.args());
            case "ZRANGE" -> evalZrange(cmd.args());
            case "ZRANGEBYSCORE" -> evalZrangeByScore(cmd.args());
            case "GEOADD" -> evalGeoadd(cmd.args());
            case "GEOPOS" -> evalGeopos(cmd.args());
            case "GEODIST" -> evalGeodist(cmd.args());
            case "GEOHASH" -> evalGeohash(cmd.args());
            case "GEOSEARCH" -> evalGeosearch(cmd.args());
            case "APPEND" -> evalAppend(cmd.args());
            case "STRLEN" -> evalStrlen(cmd.args());
            case "GETRANGE" -> evalGetrange(cmd.args());
            case "PFADD" -> evalPfadd(cmd.args());
            case "PFCOUNT" -> evalPfcount(cmd.args());
            case "PFMERGE" -> evalPfmerge(cmd.args());
            case "PFDEBUG" -> evalPfdebug(cmd.args());
            case "HSET" -> evalHset(cmd.args());
            case "HGET" -> evalHget(cmd.args());
            case "HDEL" -> evalHdel(cmd.args());
            case "HEXISTS" -> evalHexists(cmd.args());
            case "HLEN" -> evalHlen(cmd.args());
            case "HGETALL" -> evalHgetall(cmd.args(), true, true);
            case "HKEYS" -> evalHgetall(cmd.args(), true, false);
            case "HVALS" -> evalHgetall(cmd.args(), false, true);
            case "HINCRBY" -> evalHincrby(cmd.args());
            case "SADD" -> evalSadd(cmd.args());
            case "SREM" -> evalSrem(cmd.args());
            case "SISMEMBER" -> evalSismember(cmd.args());
            case "SMEMBERS" -> evalSmembers(cmd.args());
            case "SCARD" -> evalScard(cmd.args());
            case "SINTER" -> evalSetAlgebra(cmd.args(), SetOperation.INTER);
            case "SUNION" -> evalSetAlgebra(cmd.args(), SetOperation.UNION);
            case "SDIFF" -> evalSetAlgebra(cmd.args(), SetOperation.DIFF);
            case "INFO" -> evalInfo();
            case "CLIENT" -> Resp.encode("OK", true);
            case "LATENCY" -> Resp.encodeArray(List.of());
            case "DEBUG" -> evalDebug(cmd.args());
            case "CONFIG" -> evalConfig(cmd.args());
            case "TYPE" -> evalType(cmd.args());
            case "EXISTS" -> evalExists(cmd.args());
            case "KEYS" -> evalKeys(cmd.args());
            case "BF.RESERVE" -> evalBfReserve(cmd.args());
            case "BF.ADD" -> evalBfAdd(cmd.args());
            case "BF.MADD" -> evalBfMadd(cmd.args());
            case "BF.EXISTS" -> evalBfExists(cmd.args());
            case "BF.MEXISTS" -> evalBfMexists(cmd.args());
            case "BF.CARD" -> evalBfCard(cmd.args());
            case "BF.INFO" -> evalBfInfo(cmd.args());
            case "BF.SCANDUMP" -> evalBfScandump(cmd.args());
            case "BF.LOADCHUNK" -> evalBfLoadchunk(cmd.args());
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
        if (!object.isString()) {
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
        if (!aof.rewriteInBackground(store)) {
            return Resp.encodeError("ERR Background append only file rewriting already in progress");
        }
        return Resp.encode("Background append only file rewriting started", true);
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
        if (!TypeEncoding.isCanonicalLong(object.value())) {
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

    private static byte[] invalidObjectSubcommand(List<String> args) {
        if (args.isEmpty()) {
            return wrongNumberOfArguments("object");
        }
        String subcommand = args.get(0).toUpperCase(Locale.ROOT);
        if (!subcommand.equals("ENCODING") && !subcommand.equals("IDLETIME") && !subcommand.equals("FREQ")) {
            return Resp.encodeError("ERR unknown subcommand '" + args.get(0) + "'. Try OBJECT HELP.");
        }
        if (args.size() != 2) {
            return wrongNumberOfArguments("object|" + subcommand.toLowerCase(Locale.ROOT));
        }
        return null;
    }

    private byte[] evalObject(List<String> args) {
        byte[] invalid = invalidObjectSubcommand(args);
        if (invalid != null) {
            return invalid;
        }
        String subcommand = args.get(0).toUpperCase(Locale.ROOT);
        String key = args.get(1);
        RedisObject object = store.peek(key);
        if (object == null) {
            return Resp.encodeNil();
        }
        boolean lfu = store.evictionPolicy() == EvictionPolicy.ALLKEYS_LFU;
        if (subcommand.equals("IDLETIME")) {
            if (lfu) {
                return Resp.encodeError("ERR An LFU maxmemory policy is selected, idle time not tracked. Please note that when switching between policies at runtime LRU and LFU data will take some time to adjust.");
            }
            return Resp.encodeInteger(store.idleSeconds(key));
        }
        if (subcommand.equals("FREQ")) {
            if (!lfu) {
                return Resp.encodeError("ERR An LFU maxmemory policy is not selected, access frequency not tracked. Please note that when switching between policies at runtime LRU and LFU data will take some time to adjust.");
            }
            return Resp.encodeInteger(store.frequency(key));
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
        if (args.get(0).equalsIgnoreCase("SDSLEN") && args.size() == 2) {
            return evalDebugSdslen(args.get(1));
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

    private byte[] evalType(List<String> args) {
        RedisObject object = store.peek(args.get(0));
        return Resp.encode(object == null ? "none" : typeName(object), true);
    }

    private static String typeName(RedisObject object) {
        if (object.isString()) {
            return "string";
        }
        if (object.isList()) {
            return "list";
        }
        if (object.isSet()) {
            return "set";
        }
        if (object.isSortedSet()) {
            return "zset";
        }
        if (object.isBloom()) {
            return "MBbloom--";
        }
        return "hash";
    }

    private byte[] evalExists(List<String> args) {
        long found = 0;
        for (String key : args) {
            if (store.peek(key) != null) {
                found++;
            }
        }
        return Resp.encodeInteger(found);
    }

    private byte[] evalKeys(List<String> args) {
        String pattern = args.get(0);
        boolean everything = pattern.equals("*");
        List<String> matches = new ArrayList<>();
        store.forEachLive((key, object) -> {
            if (everything || Glob.matches(pattern, key)) {
                matches.add(key);
            }
        });
        return Resp.encodeArray(matches);
    }

    private BloomFilter existingBloom(String key) {
        RedisObject object = store.get(key);
        if (object == null) {
            return null;
        }
        if (!object.isBloom()) {
            throw new WrongTypeException();
        }
        return object.bloom();
    }

    private BloomFilter bloomForWrite(String key) {
        BloomFilter filter = existingBloom(key);
        if (filter == null) {
            filter = BloomFilter.withDefaults();
            store.put(key, RedisObject.ofBloom(filter, RedisObject.NO_EXPIRY));
        }
        return filter;
    }

    private byte[] evalBfReserve(List<String> args) {
        if (args.size() < 3) {
            return wrongNumberOfArguments("bf.reserve");
        }
        double errorRate;
        long capacity;
        try {
            errorRate = Double.parseDouble(args.get(1));
        } catch (NumberFormatException e) {
            return Resp.encodeError("ERR bad error rate");
        }
        try {
            capacity = Long.parseLong(args.get(2));
        } catch (NumberFormatException e) {
            return Resp.encodeError("ERR bad capacity");
        }
        if (!(errorRate > 0 && errorRate < 1)) {
            return Resp.encodeError("ERR (0 < error rate range < 1)");
        }
        if (capacity <= 0) {
            return Resp.encodeError("ERR (capacity should be larger than 0)");
        }
        int expansion = BloomFilter.DEFAULT_EXPANSION;
        boolean nonScaling = false;
        for (int i = 3; i < args.size(); i++) {
            String option = args.get(i).toUpperCase(Locale.ROOT);
            if (option.equals("NONSCALING")) {
                nonScaling = true;
            } else if (option.equals("EXPANSION") && i + 1 < args.size()) {
                try {
                    expansion = Integer.parseInt(args.get(++i));
                } catch (NumberFormatException e) {
                    return Resp.encodeError("ERR bad expansion");
                }
                if (expansion < 1) {
                    return Resp.encodeError("ERR expansion should be greater or equal to 1");
                }
            } else {
                return Resp.encodeError("ERR syntax error");
            }
        }
        if (store.peek(args.get(0)) != null) {
            return Resp.encodeError("ERR item exists");
        }
        store.put(args.get(0), RedisObject.ofBloom(new BloomFilter(errorRate, capacity, expansion, nonScaling), RedisObject.NO_EXPIRY));
        return Resp.encode("OK", true);
    }

    private byte[] evalBfAdd(List<String> args) {
        try {
            return Resp.encodeInteger(bloomForWrite(args.get(0)).add(args.get(1)) ? 1 : 0);
        } catch (WrongTypeException e) {
            return wrongType();
        } catch (IllegalStateException e) {
            return Resp.encodeError("ERR " + e.getMessage());
        }
    }

    private byte[] evalBfMadd(List<String> args) {
        BloomFilter filter;
        try {
            filter = bloomForWrite(args.get(0));
        } catch (WrongTypeException e) {
            return wrongType();
        }
        List<byte[]> replies = new ArrayList<>();
        for (String item : args.subList(1, args.size())) {
            try {
                replies.add(Resp.encodeInteger(filter.add(item) ? 1 : 0));
            } catch (IllegalStateException e) {
                replies.add(Resp.encodeError("ERR " + e.getMessage()));
            }
        }
        return Resp.encodeArrayOfReplies(replies);
    }

    private byte[] evalBfExists(List<String> args) {
        try {
            BloomFilter filter = existingBloom(args.get(0));
            return Resp.encodeInteger(filter != null && filter.contains(args.get(1)) ? 1 : 0);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalBfMexists(List<String> args) {
        try {
            BloomFilter filter = existingBloom(args.get(0));
            List<byte[]> replies = new ArrayList<>();
            for (String item : args.subList(1, args.size())) {
                replies.add(Resp.encodeInteger(filter != null && filter.contains(item) ? 1 : 0));
            }
            return Resp.encodeArrayOfReplies(replies);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalBfCard(List<String> args) {
        try {
            BloomFilter filter = existingBloom(args.get(0));
            return Resp.encodeInteger(filter == null ? 0 : filter.items());
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalBfInfo(List<String> args) {
        BloomFilter filter;
        try {
            filter = existingBloom(args.get(0));
        } catch (WrongTypeException e) {
            return wrongType();
        }
        if (filter == null) {
            return Resp.encodeError("ERR not found");
        }
        List<byte[]> replies = new ArrayList<>();
        replies.add(Resp.encode("Capacity", false));
        replies.add(Resp.encodeInteger(filter.capacity()));
        replies.add(Resp.encode("Size", false));
        replies.add(Resp.encodeInteger(filter.sizeInBytes()));
        replies.add(Resp.encode("Number of filters", false));
        replies.add(Resp.encodeInteger(filter.layerCount()));
        replies.add(Resp.encode("Number of items inserted", false));
        replies.add(Resp.encodeInteger(filter.items()));
        replies.add(Resp.encode("Expansion rate", false));
        replies.add(filter.isNonScaling() ? Resp.encodeNil() : Resp.encodeInteger(filter.expansion()));
        return Resp.encodeArrayOfReplies(replies);
    }

    private byte[] evalBfScandump(List<String> args) {
        BloomFilter filter;
        try {
            filter = existingBloom(args.get(0));
        } catch (WrongTypeException e) {
            return wrongType();
        }
        if (filter == null) {
            return Resp.encodeError("ERR not found");
        }
        boolean first = args.get(1).equals("0");
        return Resp.encodeArrayOfReplies(List.of(
                Resp.encodeInteger(first ? 1 : 0),
                Resp.encode(first ? filter.dump() : "", false)));
    }

    private byte[] evalBfLoadchunk(List<String> args) {
        BloomFilter filter;
        try {
            filter = BloomFilter.load(args.get(2));
        } catch (RuntimeException e) {
            return Resp.encodeError("ERR received bad data");
        }
        RedisObject existing = store.peek(args.get(0));
        long expiry = existing == null ? RedisObject.NO_EXPIRY : existing.expiresAtMillis();
        store.put(args.get(0), RedisObject.ofBloom(filter, expiry));
        return Resp.encode("OK", true);
    }

    private byte[] evalConfig(List<String> args) {
        if (args.isEmpty()) {
            return wrongNumberOfArguments("config");
        }
        String subcommand = args.get(0).toUpperCase(Locale.ROOT);
        if (subcommand.equals("GET") && args.size() == 2) {
            if (args.get(1).equalsIgnoreCase("appendfsync")) {
                return Resp.encodeArray(List.of("appendfsync", aof.fsyncPolicy().name().toLowerCase(Locale.ROOT)));
            }
            if (!args.get(1).equalsIgnoreCase("maxmemory-policy")) {
                return Resp.encodeArray(List.of());
            }
            return Resp.encodeArray(List.of("maxmemory-policy", store.evictionPolicy().configName()));
        }
        if (subcommand.equals("SET") && args.size() == 3 && args.get(1).equalsIgnoreCase("appendfsync")) {
            try {
                aof.setFsyncPolicy(Aof.FsyncPolicy.valueOf(args.get(2).toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                return Resp.encodeError("ERR CONFIG SET failed (possibly related to argument 'appendfsync') - argument(s) must be one of the following: always, everysec, no");
            }
            return Resp.encode("OK", true);
        }
        if (subcommand.equals("SET") && args.size() == 3) {
            if (!args.get(1).equalsIgnoreCase("maxmemory-policy")) {
                return Resp.encodeError("ERR Unknown option or number of arguments for CONFIG SET - '" + args.get(1) + "'");
            }
            EvictionPolicy policy = EvictionPolicy.fromConfigName(args.get(2));
            if (policy == null) {
                return Resp.encodeError("ERR CONFIG SET failed (possibly related to argument 'maxmemory-policy') - argument(s) must be one of the following: allkeys-random, allkeys-lru, allkeys-lfu");
            }
            store.setEvictionPolicy(policy);
            return Resp.encode("OK", true);
        }
        return Resp.encodeError("ERR unknown subcommand '" + args.get(0) + "'. Try CONFIG HELP.");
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
        list.pushAll(args.subList(1, args.size()), head);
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

    private RedisSortedSet existingSortedSet(String key) {
        RedisObject object = store.get(key);
        if (object == null) {
            return null;
        }
        if (!object.isSortedSet()) {
            throw new WrongTypeException();
        }
        return object.sortedSet();
    }

    private RedisSortedSet sortedSetForWrite(String key) {
        RedisSortedSet existing = existingSortedSet(key);
        if (existing != null) {
            return existing;
        }
        RedisSortedSet created = new RedisSortedSet();
        store.put(key, RedisObject.ofSortedSet(created, RedisObject.NO_EXPIRY));
        return created;
    }

    private byte[] evalZadd(List<String> args) {
        String key = args.get(0);
        boolean nx = false;
        boolean xx = false;
        boolean ch = false;
        int i = 1;
        for (; i < args.size(); i++) {
            String flag = args.get(i).toUpperCase(Locale.ROOT);
            if (flag.equals("NX")) {
                nx = true;
            } else if (flag.equals("XX")) {
                xx = true;
            } else if (flag.equals("CH")) {
                ch = true;
            } else {
                break;
            }
        }
        List<String> pairs = args.subList(i, args.size());
        if (pairs.isEmpty() || pairs.size() % 2 != 0) {
            return Resp.encodeError("ERR syntax error");
        }
        if (nx && xx) {
            return Resp.encodeError("ERR XX and NX options at the same time are not compatible");
        }
        double[] newScores = new double[pairs.size() / 2];
        try {
            for (int p = 0; p < newScores.length; p++) {
                newScores[p] = Scores.parse(pairs.get(2 * p));
            }
        } catch (NumberFormatException e) {
            return notAFloat();
        }
        List<String> members = new ArrayList<>();
        for (int p = 0; p < newScores.length; p++) {
            members.add(pairs.get(2 * p + 1));
        }
        return applyZadd(key, nx, xx, ch, newScores, members);
    }

    private byte[] applyZadd(String key, boolean nx, boolean xx, boolean ch, double[] newScores, List<String> members) {
        try {
            if (xx && existingSortedSet(key) == null) {
                return Resp.encodeInteger(0);
            }
            RedisSortedSet zset = sortedSetForWrite(key);
            int added = 0;
            int changed = 0;
            for (int p = 0; p < newScores.length; p++) {
                String member = members.get(p);
                boolean exists = zset.score(member) != null;
                if ((nx && exists) || (xx && !exists)) {
                    continue;
                }
                if (zset.put(member, newScores[p])) {
                    changed++;
                    if (!exists) {
                        added++;
                    }
                }
            }
            if (zset.size() == 0) {
                store.delete(key);
            }
            return Resp.encodeInteger(ch ? changed : added);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZincrby(List<String> args) {
        double increment;
        try {
            increment = Scores.parse(args.get(1));
        } catch (NumberFormatException e) {
            return notAFloat();
        }
        try {
            RedisSortedSet zset = sortedSetForWrite(args.get(0));
            Double old = zset.score(args.get(2));
            double updated = (old == null ? 0 : old) + increment;
            if (Double.isNaN(updated)) {
                return Resp.encodeError("ERR resulting score is not a number (NaN)");
            }
            zset.put(args.get(2), updated);
            return Resp.encode(Scores.format(updated), false);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZrem(List<String> args) {
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            if (zset == null) {
                return Resp.encodeInteger(0);
            }
            int removed = 0;
            for (String member : args.subList(1, args.size())) {
                if (zset.remove(member)) {
                    removed++;
                }
            }
            if (zset.size() == 0) {
                store.delete(args.get(0));
            }
            return Resp.encodeInteger(removed);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZscore(List<String> args) {
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            Double score = zset == null ? null : zset.score(args.get(1));
            return score == null ? Resp.encodeNil() : Resp.encode(Scores.format(score), false);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZcard(List<String> args) {
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            return Resp.encodeInteger(zset == null ? 0 : zset.size());
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZrank(List<String> args) {
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            Integer rank = zset == null ? null : zset.rank(args.get(1));
            return rank == null ? Resp.encodeNil() : Resp.encodeInteger(rank);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZrange(List<String> args) {
        boolean withScores = args.size() == 4 && args.get(3).equalsIgnoreCase("WITHSCORES");
        if (args.size() > 4 || (args.size() == 4 && !withScores)) {
            return Resp.encodeError("ERR syntax error");
        }
        long start;
        long stop;
        try {
            start = Long.parseLong(args.get(1));
            stop = Long.parseLong(args.get(2));
        } catch (NumberFormatException e) {
            return notAnInteger();
        }
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            return encodeEntries(zset == null ? List.of() : zset.rangeByRank(start, stop), withScores);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalZrangeByScore(List<String> args) {
        boolean withScores = args.size() == 4 && args.get(3).equalsIgnoreCase("WITHSCORES");
        if (args.size() > 4 || (args.size() == 4 && !withScores)) {
            return Resp.encodeError("ERR syntax error");
        }
        ScoreRange range;
        try {
            range = ScoreRange.parse(args.get(1), args.get(2));
        } catch (NumberFormatException e) {
            return Resp.encodeError("ERR min or max is not a float");
        }
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            return encodeEntries(zset == null ? List.of() : zset.rangeByScore(range), withScores);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalGeoadd(List<String> args) {
        String key = args.get(0);
        boolean nx = false;
        boolean xx = false;
        boolean ch = false;
        int i = 1;
        for (; i < args.size(); i++) {
            String flag = args.get(i).toUpperCase(Locale.ROOT);
            if (flag.equals("NX")) {
                nx = true;
            } else if (flag.equals("XX")) {
                xx = true;
            } else if (flag.equals("CH")) {
                ch = true;
            } else {
                break;
            }
        }
        List<String> triples = args.subList(i, args.size());
        if (triples.isEmpty() || triples.size() % 3 != 0) {
            return Resp.encodeError("ERR syntax error. Try GEOADD key [x1] [y1] [name1] [x2] [y2] [name2] ... ");
        }
        if (nx && xx) {
            return Resp.encodeError("ERR XX and NX options at the same time are not compatible");
        }
        double[] scores = new double[triples.size() / 3];
        List<String> members = new ArrayList<>();
        for (int t = 0; t < scores.length; t++) {
            double lon;
            double lat;
            try {
                lon = Scores.parse(triples.get(3 * t));
                lat = Scores.parse(triples.get(3 * t + 1));
            } catch (NumberFormatException e) {
                return notAFloat();
            }
            if (!Geohash.isValid(lon, lat)) {
                return Resp.encodeError(String.format(Locale.ROOT, "ERR invalid longitude,latitude pair %f,%f", lon, lat));
            }
            scores[t] = Geohash.encode(lon, lat);
            members.add(triples.get(3 * t + 2));
        }
        return applyZadd(key, nx, xx, ch, scores, members);
    }

    private byte[] evalGeopos(List<String> args) {
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            List<byte[]> replies = new ArrayList<>();
            for (String member : args.subList(1, args.size())) {
                Double score = zset == null ? null : zset.score(member);
                if (score == null) {
                    replies.add(Resp.encodeNilArray());
                } else {
                    double[] lonLat = Geohash.decode(Geohash.bitsOf(score));
                    replies.add(Resp.encodeArray(List.of(Geo.formatCoordinate(lonLat[0]), Geo.formatCoordinate(lonLat[1]))));
                }
            }
            return Resp.encodeArrayOfReplies(replies);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalGeodist(List<String> args) {
        if (args.size() > 4) {
            return Resp.encodeError("ERR syntax error");
        }
        double unitMeters;
        try {
            unitMeters = args.size() == 4 ? Geo.unitToMeters(args.get(3)) : 1;
        } catch (IllegalArgumentException e) {
            return unsupportedUnit();
        }
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            Double first = zset == null ? null : zset.score(args.get(1));
            Double second = zset == null ? null : zset.score(args.get(2));
            if (first == null || second == null) {
                return Resp.encodeNil();
            }
            double[] a = Geohash.decode(Geohash.bitsOf(first));
            double[] b = Geohash.decode(Geohash.bitsOf(second));
            return Resp.encode(Geo.formatDistance(Geo.distance(a[0], a[1], b[0], b[1]), unitMeters), false);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalGeohash(List<String> args) {
        try {
            RedisSortedSet zset = existingSortedSet(args.get(0));
            List<byte[]> replies = new ArrayList<>();
            for (String member : args.subList(1, args.size())) {
                Double score = zset == null ? null : zset.score(member);
                replies.add(score == null ? Resp.encodeNil() : Resp.encode(Geohash.toBase32(Geohash.bitsOf(score)), false));
            }
            return Resp.encodeArrayOfReplies(replies);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalGeosearch(List<String> args) {
        String key = args.get(0);
        String fromMember = null;
        double[] fromLonLat = null;
        Geo.Shape shape = null;
        double unitMeters = 1;
        int shapes = 0;
        Boolean descending = null;
        long count = 0;
        boolean any = false;
        boolean withDist = false;
        boolean withHash = false;
        boolean withCoord = false;
        try {
            for (int i = 1; i < args.size(); i++) {
                String option = args.get(i).toUpperCase(Locale.ROOT);
                switch (option) {
                    case "FROMMEMBER" -> {
                        if (fromMember != null || fromLonLat != null) {
                            return Resp.encodeError("ERR exactly one of FROMMEMBER or FROMLONLAT can be specified for GEOSEARCH");
                        }
                        fromMember = args.get(++i);
                    }
                    case "FROMLONLAT" -> {
                        if (fromMember != null || fromLonLat != null) {
                            return Resp.encodeError("ERR exactly one of FROMMEMBER or FROMLONLAT can be specified for GEOSEARCH");
                        }
                        fromLonLat = new double[]{Scores.parse(args.get(++i)), Scores.parse(args.get(++i))};
                        if (!Geohash.isValid(fromLonLat[0], fromLonLat[1])) {
                            return Resp.encodeError(String.format(Locale.ROOT, "ERR invalid longitude,latitude pair %f,%f", fromLonLat[0], fromLonLat[1]));
                        }
                    }
                    case "BYRADIUS" -> {
                        double radius = Scores.parse(args.get(++i));
                        unitMeters = Geo.unitToMeters(args.get(++i));
                        shape = new Geo.Radius(radius * unitMeters);
                        shapes++;
                    }
                    case "BYBOX" -> {
                        double width = Scores.parse(args.get(++i));
                        double height = Scores.parse(args.get(++i));
                        unitMeters = Geo.unitToMeters(args.get(++i));
                        shape = new Geo.Box(width * unitMeters, height * unitMeters);
                        shapes++;
                    }
                    case "ASC" -> descending = false;
                    case "DESC" -> descending = true;
                    case "COUNT" -> {
                        count = Long.parseLong(args.get(++i));
                        if (count <= 0) {
                            return Resp.encodeError("ERR COUNT must be > 0");
                        }
                        if (i + 1 < args.size() && args.get(i + 1).equalsIgnoreCase("ANY")) {
                            any = true;
                            i++;
                        }
                    }
                    case "WITHDIST" -> withDist = true;
                    case "WITHHASH" -> withHash = true;
                    case "WITHCOORD" -> withCoord = true;
                    default -> {
                        return Resp.encodeError("ERR syntax error");
                    }
                }
            }
        } catch (IndexOutOfBoundsException e) {
            return Resp.encodeError("ERR syntax error");
        } catch (NumberFormatException e) {
            return notAFloat();
        } catch (IllegalArgumentException e) {
            return unsupportedUnit();
        }
        if (fromMember == null && fromLonLat == null) {
            return Resp.encodeError("ERR exactly one of FROMMEMBER or FROMLONLAT can be specified for GEOSEARCH");
        }
        if (shapes != 1) {
            return Resp.encodeError("ERR exactly one of BYRADIUS and BYBOX can be specified for GEOSEARCH");
        }
        try {
            RedisSortedSet zset = existingSortedSet(key);
            if (zset == null) {
                return Resp.encodeArray(List.of());
            }
            if (fromMember != null) {
                Double score = zset.score(fromMember);
                if (score == null) {
                    return Resp.encodeError("ERR could not decode requested zset member");
                }
                fromLonLat = Geohash.decode(Geohash.bitsOf(score));
            }
            List<Geo.Hit> hits = Geo.search(zset, fromLonLat[0], fromLonLat[1], shape);
            if (descending == null && count > 0 && !any) {
                descending = false;
            }
            if (descending != null) {
                Geo.sortByDistance(hits, descending);
            }
            if (count > 0 && hits.size() > count) {
                hits = hits.subList(0, (int) count);
            }
            List<byte[]> replies = new ArrayList<>();
            for (Geo.Hit hit : hits) {
                if (!withDist && !withHash && !withCoord) {
                    replies.add(Resp.encode(hit.member(), false));
                    continue;
                }
                List<byte[]> item = new ArrayList<>();
                item.add(Resp.encode(hit.member(), false));
                if (withDist) {
                    item.add(Resp.encode(Geo.formatDistance(hit.distanceMeters(), unitMeters), false));
                }
                if (withHash) {
                    item.add(Resp.encodeInteger(hit.score()));
                }
                if (withCoord) {
                    double[] lonLat = Geohash.decode(hit.score());
                    item.add(Resp.encodeArray(List.of(Geo.formatCoordinate(lonLat[0]), Geo.formatCoordinate(lonLat[1]))));
                }
                replies.add(Resp.encodeArrayOfReplies(item));
            }
            return Resp.encodeArrayOfReplies(replies);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalAppend(List<String> args) {
        String key = args.get(0);
        String suffix = args.get(1);
        RedisObject object = store.get(key);
        if (object == null) {
            store.put(key, new RedisObject(suffix, RedisObject.NO_EXPIRY));
            return Resp.encodeInteger(suffix.length());
        }
        if (!object.isString()) {
            return wrongType();
        }
        Sds sds = object.sds();
        if (sds == null) {
            if ((long) object.value().length() + suffix.length() > Sds.MAX_STRING_BYTES) {
                return Resp.encodeError("ERR string exceeds maximum allowed size (proto-max-bulk-len)");
            }
            sds = new Sds(object.value());
            store.put(key, RedisObject.ofSds(sds, object.expiresAtMillis()));
        } else if ((long) sds.length() + suffix.length() > Sds.MAX_STRING_BYTES) {
            return Resp.encodeError("ERR string exceeds maximum allowed size (proto-max-bulk-len)");
        }
        sds.append(suffix);
        return Resp.encodeInteger(sds.length());
    }

    private byte[] evalStrlen(List<String> args) {
        RedisObject object = store.get(args.get(0));
        if (object == null) {
            return Resp.encodeInteger(0);
        }
        if (!object.isString()) {
            return wrongType();
        }
        Sds sds = object.sds();
        return Resp.encodeInteger(sds != null ? sds.length() : object.value().length());
    }

    private byte[] evalGetrange(List<String> args) {
        long start;
        long end;
        try {
            start = Long.parseLong(args.get(1));
            end = Long.parseLong(args.get(2));
        } catch (NumberFormatException e) {
            return notAnInteger();
        }
        RedisObject object = store.get(args.get(0));
        if (object == null) {
            return Resp.encode("", false);
        }
        if (!object.isString()) {
            return wrongType();
        }
        String value = object.value();
        long length = value.length();
        if (start < 0 && end < 0 && start > end) {
            return Resp.encode("", false);
        }
        if (start < 0) {
            start = Math.max(0, length + start);
        }
        if (end < 0) {
            end = Math.max(0, length + end);
        }
        end = Math.min(end, length - 1);
        if (length == 0 || start > end) {
            return Resp.encode("", false);
        }
        return Resp.encode(value.substring((int) start, (int) end + 1), false);
    }

    private byte[] evalDebugSdslen(String key) {
        RedisObject object = store.get(key);
        if (object == null) {
            return Resp.encodeError("ERR no such key");
        }
        if (!object.isString() || object.encoding() == TypeEncoding.ENCODING_INT) {
            return Resp.encodeError("ERR Not an sds encoded string.");
        }
        Sds sds = object.sds();
        int length = sds != null ? sds.length() : object.value().length();
        int available = sds != null ? sds.available() : 0;
        String header = sds != null ? sds.headerType() : "sdshdr8";
        return Resp.encode("val_sds_len:" + length + ", val_sds_avail:" + available + ", val_sds_header:" + header, true);
    }

    private static final class NotAHyperLogLogException extends RuntimeException {
        NotAHyperLogLogException() {
            super(null, null, false, false);
        }
    }

    private byte[] existingHyperLogLog(String key) {
        RedisObject object = store.get(key);
        if (object == null) {
            return null;
        }
        if (!object.isString()) {
            throw new WrongTypeException();
        }
        byte[] bytes = object.sds() != null ? object.sds().toBytes() : object.value().getBytes(StandardCharsets.ISO_8859_1);
        if (!HyperLogLog.isValid(bytes)) {
            throw new NotAHyperLogLogException();
        }
        return bytes;
    }

    private void storeHyperLogLog(String key, byte[] bytes) {
        RedisObject old = store.get(key);
        long expiry = old == null ? RedisObject.NO_EXPIRY : old.expiresAtMillis();
        store.put(key, RedisObject.ofSds(new Sds(bytes), expiry));
    }

    private static byte[] notAHyperLogLog() {
        return Resp.encodeError("WRONGTYPE Key is not a valid HyperLogLog string value.");
    }

    private byte[] evalPfadd(List<String> args) {
        try {
            String key = args.get(0);
            byte[] bytes = existingHyperLogLog(key);
            boolean created = bytes == null;
            if (created) {
                bytes = HyperLogLog.empty();
            }
            boolean[] changed = new boolean[1];
            byte[] updated = HyperLogLog.add(bytes, args.subList(1, args.size()), changed);
            if (created && !changed[0]) {
                HyperLogLog.invalidateCachedCount(updated);
            }
            if (created || changed[0]) {
                storeHyperLogLog(key, updated);
            }
            return Resp.encodeInteger(created || changed[0] ? 1 : 0);
        } catch (WrongTypeException e) {
            return wrongType();
        } catch (NotAHyperLogLogException e) {
            return notAHyperLogLog();
        } catch (HyperLogLog.CorruptedException e) {
            return Resp.encodeError("INVALIDOBJ Corrupted HLL object detected");
        }
    }

    private byte[] evalPfcount(List<String> args) {
        try {
            if (args.size() == 1) {
                byte[] bytes = existingHyperLogLog(args.get(0));
                if (bytes == null) {
                    return Resp.encodeInteger(0);
                }
                long cached = HyperLogLog.cachedCount(bytes);
                if (cached >= 0) {
                    return Resp.encodeInteger(cached);
                }
                long count = HyperLogLog.count(HyperLogLog.registers(bytes));
                HyperLogLog.storeCachedCount(bytes, count);
                RedisObject object = store.get(args.get(0));
                store.put(args.get(0), RedisObject.ofSds(new Sds(bytes), object.expiresAtMillis()));
                return Resp.encodeInteger(count);
            }
            byte[] max = new byte[HyperLogLog.REGISTERS];
            for (String key : args) {
                byte[] bytes = existingHyperLogLog(key);
                if (bytes != null) {
                    HyperLogLog.mergeInto(max, HyperLogLog.registers(bytes));
                }
            }
            return Resp.encodeInteger(HyperLogLog.count(max));
        } catch (WrongTypeException e) {
            return wrongType();
        } catch (NotAHyperLogLogException e) {
            return notAHyperLogLog();
        } catch (HyperLogLog.CorruptedException e) {
            return Resp.encodeError("INVALIDOBJ Corrupted HLL object detected");
        }
    }

    private byte[] evalPfmerge(List<String> args) {
        try {
            byte[] max = new byte[HyperLogLog.REGISTERS];
            boolean anyDense = false;
            byte[] destination = existingHyperLogLog(args.get(0));
            for (String key : args) {
                byte[] bytes = existingHyperLogLog(key);
                if (bytes != null) {
                    anyDense |= !HyperLogLog.isSparse(bytes);
                    HyperLogLog.mergeInto(max, HyperLogLog.registers(bytes));
                }
            }
            byte[] merged = anyDense ? HyperLogLog.encodeDense(max) : HyperLogLog.encodeSparseOrDense(max);
            HyperLogLog.markCachedCountStale(destination, merged);
            storeHyperLogLog(args.get(0), merged);
            return Resp.encode("OK", true);
        } catch (WrongTypeException e) {
            return wrongType();
        } catch (NotAHyperLogLogException e) {
            return notAHyperLogLog();
        } catch (HyperLogLog.CorruptedException e) {
            return Resp.encodeError("INVALIDOBJ Corrupted HLL object detected");
        }
    }

    private byte[] evalPfdebug(List<String> args) {
        if (!args.get(0).equalsIgnoreCase("ENCODING")) {
            return Resp.encodeError("ERR Unknown PFDEBUG subcommand '" + args.get(0) + "'");
        }
        try {
            byte[] bytes = existingHyperLogLog(args.get(1));
            if (bytes == null) {
                return Resp.encodeError("ERR The specified key does not exist");
            }
            return Resp.encode(HyperLogLog.isSparse(bytes) ? "sparse" : "dense", true);
        } catch (WrongTypeException e) {
            return wrongType();
        } catch (NotAHyperLogLogException e) {
            return notAHyperLogLog();
        } catch (HyperLogLog.CorruptedException e) {
            return Resp.encodeError("INVALIDOBJ Corrupted HLL object detected");
        }
    }

    private RedisHash existingHash(String key) {
        RedisObject object = store.get(key);
        if (object == null) {
            return null;
        }
        if (!object.isHash()) {
            throw new WrongTypeException();
        }
        return object.hash();
    }

    private RedisHash hashForWrite(String key) {
        RedisHash existing = existingHash(key);
        if (existing != null) {
            return existing;
        }
        RedisHash created = new RedisHash();
        store.put(key, RedisObject.ofHash(created, RedisObject.NO_EXPIRY));
        return created;
    }

    private byte[] evalHset(List<String> args) {
        if (args.size() % 2 == 0) {
            return wrongNumberOfArguments("hset");
        }
        try {
            RedisHash hash = hashForWrite(args.get(0));
            int added = 0;
            for (int i = 1; i < args.size(); i += 2) {
                if (hash.put(args.get(i), args.get(i + 1))) {
                    added++;
                }
            }
            return Resp.encodeInteger(added);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalHget(List<String> args) {
        try {
            RedisHash hash = existingHash(args.get(0));
            String value = hash == null ? null : hash.get(args.get(1));
            return value == null ? Resp.encodeNil() : Resp.encode(value, false);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalHdel(List<String> args) {
        try {
            RedisHash hash = existingHash(args.get(0));
            if (hash == null) {
                return Resp.encodeInteger(0);
            }
            int removed = 0;
            for (String field : args.subList(1, args.size())) {
                if (hash.remove(field)) {
                    removed++;
                }
            }
            if (hash.size() == 0) {
                store.delete(args.get(0));
            }
            return Resp.encodeInteger(removed);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalHexists(List<String> args) {
        try {
            RedisHash hash = existingHash(args.get(0));
            return Resp.encodeInteger(hash != null && hash.get(args.get(1)) != null ? 1 : 0);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalHlen(List<String> args) {
        try {
            RedisHash hash = existingHash(args.get(0));
            return Resp.encodeInteger(hash == null ? 0 : hash.size());
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalHgetall(List<String> args, boolean fields, boolean values) {
        try {
            RedisHash hash = existingHash(args.get(0));
            List<String> flat = new ArrayList<>();
            if (hash != null) {
                for (Map.Entry<String, String> entry : hash.entries()) {
                    if (fields) {
                        flat.add(entry.getKey());
                    }
                    if (values) {
                        flat.add(entry.getValue());
                    }
                }
            }
            return Resp.encodeArray(flat);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalHincrby(List<String> args) {
        if (!TypeEncoding.isCanonicalLong(args.get(2))) {
            return notAnInteger();
        }
        long increment = Long.parseLong(args.get(2));
        try {
            RedisHash hash = hashForWrite(args.get(0));
            String current = hash.get(args.get(1));
            long value = 0;
            if (current != null) {
                if (!TypeEncoding.isCanonicalLong(current)) {
                    return Resp.encodeError("ERR hash value is not an integer");
                }
                value = Long.parseLong(current);
            }
            long updated;
            try {
                updated = Math.addExact(value, increment);
            } catch (ArithmeticException e) {
                return Resp.encodeError("ERR increment or decrement would overflow");
            }
            hash.put(args.get(1), Long.toString(updated));
            return Resp.encodeInteger(updated);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private static byte[] unsupportedUnit() {
        return Resp.encodeError("ERR unsupported unit provided. please use M, KM, FT, MI");
    }

    private static byte[] encodeEntries(List<Skiplist.Entry> entries, boolean withScores) {
        List<String> flat = new ArrayList<>();
        for (Skiplist.Entry entry : entries) {
            flat.add(entry.member());
            if (withScores) {
                flat.add(Scores.format(entry.score()));
            }
        }
        return Resp.encodeArray(flat);
    }

    private static byte[] notAFloat() {
        return Resp.encodeError("ERR value is not a valid float");
    }

    private enum SetOperation { INTER, UNION, DIFF }

    private static final class WrongTypeException extends RuntimeException {
        WrongTypeException() {
            super(null, null, false, false);
        }
    }

    private RedisSet existingSet(String key) {
        RedisObject object = store.get(key);
        if (object == null) {
            return null;
        }
        if (!object.isSet()) {
            throw new WrongTypeException();
        }
        return object.set();
    }

    private byte[] evalSadd(List<String> args) {
        if (args.size() < 2) {
            return wrongNumberOfArguments("sadd");
        }
        String key = args.get(0);
        RedisObject object = store.get(key);
        if (object != null && !object.isSet()) {
            return wrongType();
        }
        if (object == null) {
            object = RedisObject.ofSet(new RedisSet(), RedisObject.NO_EXPIRY);
            store.put(key, object);
        }
        int added = 0;
        for (String member : args.subList(1, args.size())) {
            if (object.set().add(member)) {
                added++;
            }
        }
        return Resp.encodeInteger(added);
    }

    private byte[] evalSrem(List<String> args) {
        if (args.size() < 2) {
            return wrongNumberOfArguments("srem");
        }
        try {
            RedisSet set = existingSet(args.get(0));
            if (set == null) {
                return Resp.encodeInteger(0);
            }
            int removed = 0;
            for (String member : args.subList(1, args.size())) {
                if (set.remove(member)) {
                    removed++;
                }
            }
            if (set.size() == 0) {
                store.delete(args.get(0));
            }
            return Resp.encodeInteger(removed);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalSismember(List<String> args) {
        if (args.size() != 2) {
            return wrongNumberOfArguments("sismember");
        }
        try {
            RedisSet set = existingSet(args.get(0));
            return Resp.encodeInteger(set != null && set.contains(args.get(1)) ? 1 : 0);
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalSmembers(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("smembers");
        }
        try {
            RedisSet set = existingSet(args.get(0));
            return Resp.encodeArray(set == null ? List.of() : set.members());
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalScard(List<String> args) {
        if (args.size() != 1) {
            return wrongNumberOfArguments("scard");
        }
        try {
            RedisSet set = existingSet(args.get(0));
            return Resp.encodeInteger(set == null ? 0 : set.size());
        } catch (WrongTypeException e) {
            return wrongType();
        }
    }

    private byte[] evalSetAlgebra(List<String> keys, SetOperation operation) {
        if (keys.isEmpty()) {
            return wrongNumberOfArguments(operation.name().toLowerCase());
        }
        List<RedisSet> sets = new ArrayList<>();
        try {
            for (String key : keys) {
                sets.add(existingSet(key));
            }
        } catch (WrongTypeException e) {
            return wrongType();
        }
        return Resp.encodeArray(switch (operation) {
            case INTER -> intersection(sets);
            case UNION -> union(sets);
            case DIFF -> difference(sets);
        });
    }

    private static List<String> intersection(List<RedisSet> sets) {
        if (sets.contains(null)) {
            return List.of();
        }
        RedisSet smallest = sets.stream().min(Comparator.comparingInt(RedisSet::size)).orElseThrow();
        List<String> result = new ArrayList<>();
        for (String member : smallest.members()) {
            if (sets.stream().allMatch(set -> set == smallest || set.contains(member))) {
                result.add(member);
            }
        }
        return result;
    }

    private static List<String> union(List<RedisSet> sets) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (RedisSet set : sets) {
            if (set != null) {
                result.addAll(set.members());
            }
        }
        return new ArrayList<>(result);
    }

    private static List<String> difference(List<RedisSet> sets) {
        if (sets.get(0) == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String member : sets.get(0).members()) {
            if (sets.stream().skip(1).noneMatch(set -> set != null && set.contains(member))) {
                result.add(member);
            }
        }
        return result;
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
