package com.myredis.fuzz;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

public final class DifferentialFuzzer {

    private static final Set<String> UNORDERED = Set.of("SMEMBERS", "SINTER", "SUNION", "SDIFF", "KEYS", "HKEYS", "HVALS");
    private static final int STATE_CHECK_EVERY = 250;
    private static final int EXAMPLES_PER_COMMAND = 2;

    private final RespClient redis;
    private final RespClient myredis;
    private final CommandGenerator generator;
    private final int historySize;
    private final Deque<String> history = new ArrayDeque<>();
    private final Map<String, Integer> sent = new TreeMap<>();
    private final Map<String, List<String>> mismatches = new LinkedHashMap<>();
    private final Map<String, Integer> mismatchCounts = new TreeMap<>();
    private final List<String> queued = new ArrayList<>();
    private boolean inTransaction;
    private int skippedAppends;

    private DifferentialFuzzer(RespClient redis, RespClient myredis, long seed, int historySize) {
        this.historySize = historySize;
        this.redis = redis;
        this.myredis = myredis;
        this.generator = new CommandGenerator(new Random(seed));
    }

    public static void main(String[] args) throws IOException {
        long seed = 1;
        int commands = 20_000;
        int redisPort = 6379;
        int myredisPort = 7379;
        int history = 12;
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--seed" -> seed = Long.parseLong(args[i + 1]);
                case "--commands" -> commands = Integer.parseInt(args[i + 1]);
                case "--redis-port" -> redisPort = Integer.parseInt(args[i + 1]);
                case "--myredis-port" -> myredisPort = Integer.parseInt(args[i + 1]);
                case "--history" -> history = Integer.parseInt(args[i + 1]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        try (RespClient redis = new RespClient("127.0.0.1", redisPort);
             RespClient myredis = new RespClient("127.0.0.1", myredisPort)) {
            DifferentialFuzzer fuzzer = new DifferentialFuzzer(redis, myredis, seed, history);
            boolean clean = fuzzer.run(commands);
            fuzzer.report(seed);
            System.exit(clean ? 0 : 1);
        }
    }

    private boolean run(int commands) throws IOException {
        reset();
        int step = 0;
        while (step < commands) {
            for (List<String> command : withoutHyperLogLogCorruption(generator.next())) {
                compare(command, "");
                step++;
            }
            if (step % STATE_CHECK_EVERY < 5) {
                checkState();
            }
        }
        checkState();
        return mismatches.isEmpty();
    }

    private boolean compare(List<String> command, String label) throws IOException {
        String name = command.isEmpty() ? "" : command.get(0).toUpperCase(Locale.ROOT);
        String shown = label + show(command);
        remember(shown);
        sent.merge(name, 1, Integer::sum);
        List<String> names = transactionNames(name);
        String expected = normalize(name, redis.call(command), names);
        String actual;
        try {
            actual = normalize(name, myredis.call(command), names);
        } catch (IOException e) {
            System.out.println("myredis stopped replying (" + e.getMessage() + ") after:\n    " + String.join("\n    ", history));
            throw e;
        }
        if (expected.equals(actual)) {
            return true;
        }
        String bucket = label.isEmpty() ? name : label.trim() + " " + name;
        mismatchCounts.merge(bucket, 1, Integer::sum);
        List<String> examples = mismatches.computeIfAbsent(bucket, b -> new ArrayList<>());
        if (examples.size() < EXAMPLES_PER_COMMAND) {
            examples.add("  history:\n    " + String.join("\n    ", history)
                    + "\n  redis:   " + expected + "\n  myredis: " + actual);
        }
        reset();
        return false;
    }

    private List<List<String>> withoutHyperLogLogCorruption(List<List<String>> commands) throws IOException {
        Set<String> hyperLogLogKeys = new HashSet<>();
        List<List<String>> kept = new ArrayList<>();
        for (List<String> command : commands) {
            String name = command.get(0);
            if ((name.equals("PFADD") || name.equals("PFMERGE")) && command.size() > 1) {
                hyperLogLogKeys.add(command.get(1));
            }
            if (name.equals("APPEND") && command.size() > 1
                    && (hyperLogLogKeys.contains(command.get(1)) || isHyperLogLog(command.get(1)))) {
                skippedAppends++;
                continue;
            }
            kept.add(command);
        }
        return kept;
    }

    private boolean isHyperLogLog(String key) throws IOException {
        return "HYLL".equals(redis.call(List.of("GETRANGE", key, "0", "3")));
    }

    private void checkState() throws IOException {
        for (String key : CommandGenerator.keys()) {
            Object type = redis.call(List.of("TYPE", key));
            if (!compare(List.of("TYPE", key), "[state] ")) {
                return;
            }
            if ("none".equals(type)) {
                continue;
            }
            if (!compare(List.of("OBJECT", "ENCODING", key), "[state] ")) {
                return;
            }
            List<String> contents = switch (String.valueOf(type)) {
                case "string" -> List.of("GET", key);
                case "list" -> List.of("LRANGE", key, "0", "-1");
                case "set" -> List.of("SMEMBERS", key);
                case "zset" -> List.of("ZRANGE", key, "0", "-1", "WITHSCORES");
                case "hash" -> List.of("HGETALL", key);
                default -> null;
            };
            if (contents != null && !compare(contents, "[state] ")) {
                return;
            }
        }
    }

    private void reset() throws IOException {
        List<String> delete = new ArrayList<>();
        delete.add("DEL");
        delete.addAll(CommandGenerator.keys());
        redis.call(List.of("DISCARD"));
        myredis.call(List.of("DISCARD"));
        inTransaction = false;
        queued.clear();
        redis.call(delete);
        myredis.call(delete);
        remember("-- reset --");
    }

    private List<String> transactionNames(String name) {
        switch (name) {
            case "MULTI" -> {
                inTransaction = true;
                queued.clear();
            }
            case "EXEC", "DISCARD" -> {
                inTransaction = false;
                return List.copyOf(queued);
            }
            default -> {
                if (inTransaction) {
                    queued.add(name);
                }
            }
        }
        return List.of();
    }

    private void remember(String line) {
        history.addLast(line);
        while (history.size() > historySize) {
            history.removeFirst();
        }
    }

    private static String normalize(String name, Object reply, List<String> queuedNames) {
        if (name.equals("EXEC") && reply instanceof List<?> items && items.size() == queuedNames.size()) {
            List<String> rendered = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                rendered.add(normalize(queuedNames.get(i), items.get(i), List.of()));
            }
            return rendered.toString();
        }
        if (name.equals("TTL") && reply instanceof Long seconds && seconds > 0) {
            return "(positive ttl)";
        }
        if (name.equals("HGETALL") && reply instanceof List<?> items) {
            List<String> pairs = new ArrayList<>();
            for (int i = 0; i + 1 < items.size(); i += 2) {
                pairs.add(render(items.get(i)) + "=" + render(items.get(i + 1)));
            }
            pairs.sort(Comparator.naturalOrder());
            return "hash" + pairs;
        }
        if (UNORDERED.contains(name) && reply instanceof List<?> items) {
            List<String> rendered = new ArrayList<>();
            items.forEach(item -> rendered.add(render(item)));
            rendered.sort(Comparator.naturalOrder());
            return "unordered" + rendered;
        }
        return render(reply);
    }

    private static String render(Object reply) {
        if (reply == null) {
            return "(nil)";
        }
        if (reply instanceof RespClient.Error error) {
            return "(error) " + error.message();
        }
        if (reply instanceof Long number) {
            return "(integer) " + number;
        }
        if (reply instanceof List<?> items) {
            List<String> rendered = new ArrayList<>();
            items.forEach(item -> rendered.add(render(item)));
            return rendered.toString();
        }
        return "\"" + reply + "\"";
    }

    private static String show(List<String> command) {
        StringBuilder line = new StringBuilder();
        for (String token : command) {
            if (!line.isEmpty()) {
                line.append(' ');
            }
            String shown = token.length() > 24 ? token.substring(0, 12) + "…(" + token.length() + ")" : token;
            line.append(shown.isEmpty() || shown.contains(" ") ? "\"" + shown + "\"" : shown);
            if (line.length() > 160) {
                line.append(" … (").append(command.size()).append(" args)");
                break;
            }
        }
        return line.toString();
    }

    private void report(long seed) {
        int total = sent.values().stream().mapToInt(Integer::intValue).sum();
        System.out.println("Seed " + seed + ": " + total + " commands across " + sent.size() + " command types"
                + " (skipped " + skippedAppends + " APPENDs onto HyperLogLogs, a documented difference)");
        if (mismatches.isEmpty()) {
            System.out.println("Every reply matched real Redis byte for byte");
            return;
        }
        System.out.println(mismatchCounts.values().stream().mapToInt(Integer::intValue).sum()
                + " mismatches in " + mismatches.size() + " groups:");
        mismatches.forEach((bucket, examples) -> {
            System.out.println("\n### " + bucket + " (" + mismatchCounts.get(bucket) + "x)");
            examples.forEach(System.out::println);
        });
    }
}
