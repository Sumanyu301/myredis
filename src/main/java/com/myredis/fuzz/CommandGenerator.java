package com.myredis.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

final class CommandGenerator {

    static final String PREFIX = "fz:";
    static final int KEY_COUNT = 8;

    private static final String[] WORDS = {"a", "b", "c", "d", "e", "f", "g", "h", "apple", "zebra", "", " "};
    private static final String[] NUMBERS = {"0", "1", "2", "3", "7", "10", "-1", "-42", "100", "255", "256", "65535",
            "65536", "2147483647", "2147483648", "-2147483649", "9223372036854775807", "-9223372036854775808",
            "9223372036854775808", "007", "+5", "1.5", "-0", "3e2", " 1", "12345678901234567890"};
    private static final String[] SCORES = {"0", "1", "-1", "1.5", "2.5", "-3.25", "100", "1e10", "0.1", "1e-5",
            "inf", "-inf", "+inf", "3", "3.0", "10"};
    private static final String[] RANGE_BOUNDS = {"-inf", "+inf", "0", "1", "(1", "2.5", "(2.5", "-1", "100", "(100"};
    private static final String[] PATTERNS = {"*", "fz:*", "fz:k?", "fz:k[0-3]", "fz:k[^0-3]", "fz:*1", "*k\\1",
            "fz:k[a-z]", "fz:[k]*", "?"};

    private final Random random;

    CommandGenerator(Random random) {
        this.random = random;
    }

    static List<String> keys() {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < KEY_COUNT; i++) {
            keys.add(PREFIX + "k" + i);
        }
        return keys;
    }

    List<List<String>> next() {
        if (random.nextInt(40) == 0) {
            List<List<String>> block = new ArrayList<>();
            block.add(List.of("MULTI"));
            int size = 1 + random.nextInt(4);
            for (int i = 0; i < size; i++) {
                block.add(single());
            }
            block.add(List.of(random.nextInt(8) == 0 ? "DISCARD" : "EXEC"));
            return block;
        }
        return List.of(single());
    }

    private List<String> single() {
        List<String> command = switch (random.nextInt(25)) {
            case 0, 1 -> strings();
            case 2, 3, 4 -> lists();
            case 5, 6, 7 -> sets();
            case 8, 9, 10 -> sortedSets();
            case 11, 12, 13 -> hashes();
            case 14, 15 -> hyperLogLogs();
            case 16 -> geo();
            case 17, 18 -> keyspace();
            case 19, 20 -> List.of("OBJECT", "ENCODING", key());
            case 21 -> List.of(pick("PING", "ECHO"), value());
            default -> bulkGrowth();
        };
        if (random.nextInt(60) == 0 && command.size() > 1) {
            return new ArrayList<>(command.subList(0, 1 + random.nextInt(command.size() - 1)));
        }
        return command;
    }

    private List<String> strings() {
        String key = key();
        return switch (random.nextInt(9)) {
            case 0 -> List.of("SET", key, value());
            case 1 -> List.of("SET", key, value(), "EX", "1000");
            case 2 -> List.of("GET", key);
            case 3 -> List.of("APPEND", key, value());
            case 4 -> List.of("STRLEN", key);
            case 5 -> List.of("GETRANGE", key, index(), index());
            case 6 -> List.of("INCR", key);
            case 7 -> List.of("SET", key, pick(NUMBERS));
            default -> List.of("SET", key, longValue(20 + random.nextInt(60)));
        };
    }

    private List<String> lists() {
        String key = key();
        return switch (random.nextInt(8)) {
            case 0 -> with(List.of(pick("LPUSH", "RPUSH"), key), values(1 + random.nextInt(4)));
            case 1 -> List.of(pick("LPOP", "RPOP"), key);
            case 2 -> List.of(pick("LPOP", "RPOP"), key, pick("0", "1", "3", "-1", "100"));
            case 3 -> List.of("LLEN", key);
            case 4, 5 -> List.of("LRANGE", key, index(), index());
            case 6 -> List.of("LRANGE", key, "0", "-1");
            default -> with(List.of("RPUSH", key), List.of(longValue(60 + random.nextInt(20))));
        };
    }

    private List<String> sets() {
        String key = key();
        return switch (random.nextInt(9)) {
            case 0, 1 -> with(List.of("SADD", key), members(1 + random.nextInt(4)));
            case 2 -> with(List.of("SREM", key), members(1 + random.nextInt(3)));
            case 3 -> List.of("SISMEMBER", key, member());
            case 4 -> List.of("SMEMBERS", key);
            case 5 -> List.of("SCARD", key);
            case 6 -> List.of(pick("SINTER", "SUNION", "SDIFF"), key, key());
            case 7 -> List.of(pick("SINTER", "SUNION", "SDIFF"), key, key(), key());
            default -> with(List.of("SADD", key), List.of(pick(NUMBERS)));
        };
    }

    private List<String> sortedSets() {
        String key = key();
        return switch (random.nextInt(10)) {
            case 0, 1 -> with(List.of("ZADD", key), scoreMemberPairs(1 + random.nextInt(3)));
            case 2 -> List.of("ZINCRBY", key, pick(SCORES), member());
            case 3 -> with(List.of("ZREM", key), members(1 + random.nextInt(2)));
            case 4 -> List.of("ZSCORE", key, member());
            case 5 -> List.of("ZCARD", key);
            case 6 -> List.of("ZRANK", key, member());
            case 7 -> random.nextBoolean()
                    ? List.of("ZRANGE", key, index(), index())
                    : List.of("ZRANGE", key, index(), index(), "WITHSCORES");
            case 8 -> random.nextBoolean()
                    ? List.of("ZRANGEBYSCORE", key, pick(RANGE_BOUNDS), pick(RANGE_BOUNDS))
                    : List.of("ZRANGEBYSCORE", key, pick(RANGE_BOUNDS), pick(RANGE_BOUNDS), "WITHSCORES");
            default -> List.of("ZADD", key, pick(SCORES), longValue(65 + random.nextInt(5)));
        };
    }

    private List<String> hashes() {
        String key = key();
        return switch (random.nextInt(10)) {
            case 0, 1 -> with(List.of("HSET", key), fieldValuePairs(1 + random.nextInt(3)));
            case 2 -> List.of("HGET", key, member());
            case 3 -> with(List.of("HDEL", key), members(1 + random.nextInt(2)));
            case 4 -> List.of("HEXISTS", key, member());
            case 5 -> List.of("HLEN", key);
            case 6 -> List.of("HGETALL", key);
            case 7 -> List.of(pick("HKEYS", "HVALS"), key);
            case 8 -> List.of("HINCRBY", key, member(), pick(NUMBERS));
            default -> List.of("HSET", key, member(), longValue(60 + random.nextInt(10)));
        };
    }

    private List<String> hyperLogLogs() {
        String key = key();
        return switch (random.nextInt(4)) {
            case 0, 1 -> with(List.of("PFADD", key), members(random.nextInt(5)));
            case 2 -> List.of("PFCOUNT", key, key());
            default -> List.of("PFMERGE", key, key());
        };
    }

    private List<String> geo() {
        String key = key();
        String longitude = String.valueOf(-180 + random.nextInt(360) + random.nextInt(1000) / 1000.0);
        String latitude = String.valueOf(-85 + random.nextInt(170) + random.nextInt(1000) / 1000.0);
        return switch (random.nextInt(5)) {
            case 0, 1 -> List.of("GEOADD", key, longitude, latitude, member());
            case 2 -> List.of("GEOPOS", key, member(), member());
            case 3 -> List.of("GEODIST", key, member(), member(), pick("m", "km", "mi", "ft"));
            default -> List.of("GEOHASH", key, member());
        };
    }

    private List<String> keyspace() {
        return switch (random.nextInt(7)) {
            case 0 -> List.of("DEL", key(), key());
            case 1 -> List.of("EXISTS", key(), key(), key());
            case 2 -> List.of("TYPE", key());
            case 3 -> List.of("KEYS", pick(PATTERNS));
            case 4 -> List.of("EXPIRE", key(), pick("1000", "0", "-5", "abc"));
            case 5 -> List.of("TTL", key());
            default -> List.of("PEXPIREAT", key(), "4102444800000");
        };
    }

    private List<String> bulkGrowth() {
        String key = key();
        int count = pick(new int[]{100, 130, 200, 520, 600});
        List<String> items = new ArrayList<>();
        int start = random.nextInt(1000);
        return switch (random.nextInt(4)) {
            case 0 -> {
                for (int i = 0; i < count; i++) {
                    items.add(String.valueOf(start + i));
                }
                yield with(List.of("SADD", key), items);
            }
            case 1 -> {
                for (int i = 0; i < count; i++) {
                    items.add("item" + (start + i));
                }
                yield with(List.of("RPUSH", key), items);
            }
            case 2 -> {
                for (int i = 0; i < count; i++) {
                    items.add(String.valueOf(i % 50));
                    items.add("m" + (start + i));
                }
                yield with(List.of("ZADD", key), items);
            }
            default -> {
                for (int i = 0; i < count; i++) {
                    items.add("f" + (start + i));
                    items.add(String.valueOf(i));
                }
                yield with(List.of("HSET", key), items);
            }
        };
    }

    private String key() {
        return PREFIX + "k" + random.nextInt(KEY_COUNT);
    }

    private String member() {
        return random.nextBoolean() ? pick(WORDS) : pick(NUMBERS);
    }

    private String value() {
        return switch (random.nextInt(4)) {
            case 0 -> pick(NUMBERS);
            case 1 -> longValue(random.nextInt(50));
            default -> pick(WORDS);
        };
    }

    private String longValue(int length) {
        StringBuilder value = new StringBuilder();
        for (int i = 0; i < length; i++) {
            value.append((char) ('a' + random.nextInt(26)));
        }
        return value.toString();
    }

    private String index() {
        return String.valueOf(random.nextInt(21) - 10);
    }

    private List<String> values(int count) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add(value());
        }
        return values;
    }

    private List<String> members(int count) {
        List<String> members = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            members.add(member());
        }
        return members;
    }

    private List<String> scoreMemberPairs(int count) {
        List<String> pairs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            pairs.add(pick(SCORES));
            pairs.add(member());
        }
        return pairs;
    }

    private List<String> fieldValuePairs(int count) {
        List<String> pairs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            pairs.add(member());
            pairs.add(value());
        }
        return pairs;
    }

    private static List<String> with(List<String> head, List<String> tail) {
        List<String> command = new ArrayList<>(head);
        command.addAll(tail);
        return command;
    }

    private String pick(String... options) {
        return options[random.nextInt(options.length)];
    }

    private int pick(int[] options) {
        return options[random.nextInt(options.length)];
    }
}
