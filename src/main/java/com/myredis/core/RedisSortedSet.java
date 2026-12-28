package com.myredis.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

public final class RedisSortedSet {

    public static final int DEFAULT_MAX_LISTPACK_ENTRIES = 128;
    public static final int DEFAULT_MAX_LISTPACK_VALUE = 64;

    private static final Comparator<Skiplist.Entry> ORDER =
            Comparator.comparingDouble(Skiplist.Entry::score).thenComparing(Skiplist.Entry::member);

    private final int maxListpackEntries;
    private final int maxListpackValue;
    private final Random random;
    private Listpack listpack = new Listpack();
    private Skiplist skiplist;
    private Map<String, Double> scores;

    RedisSortedSet() {
        this(DEFAULT_MAX_LISTPACK_ENTRIES, DEFAULT_MAX_LISTPACK_VALUE, new Random());
    }

    RedisSortedSet(int maxListpackEntries, int maxListpackValue, Random random) {
        this.maxListpackEntries = maxListpackEntries;
        this.maxListpackValue = maxListpackValue;
        this.random = random;
    }

    public int encoding() {
        return listpack != null ? TypeEncoding.ENCODING_LISTPACK : TypeEncoding.ENCODING_SKIPLIST;
    }

    public int size() {
        return listpack != null ? listpack.size() / 2 : skiplist.size();
    }

    public Double score(String member) {
        if (listpack == null) {
            return scores.get(member);
        }
        for (Skiplist.Entry entry : listpackEntries()) {
            if (entry.member().equals(member)) {
                return entry.score();
            }
        }
        return null;
    }

    public boolean put(String member, double score) {
        Double old = score(member);
        if (old != null && old == score) {
            return false;
        }
        if (listpack != null && (size() + (old == null ? 1 : 0) > maxListpackEntries || member.length() > maxListpackValue)) {
            convertToSkiplist();
        }
        if (listpack != null) {
            List<Skiplist.Entry> entries = new ArrayList<>(listpackEntries());
            entries.removeIf(entry -> entry.member().equals(member));
            entries.add(new Skiplist.Entry(member, score));
            entries.sort(ORDER);
            rebuildListpack(entries);
        } else {
            if (old != null) {
                skiplist.delete(member, old);
            }
            skiplist.insert(member, score);
            scores.put(member, score);
        }
        return true;
    }

    public boolean remove(String member) {
        Double old = score(member);
        if (old == null) {
            return false;
        }
        if (listpack != null) {
            List<Skiplist.Entry> entries = new ArrayList<>(listpackEntries());
            entries.removeIf(entry -> entry.member().equals(member));
            rebuildListpack(entries);
        } else {
            skiplist.delete(member, old);
            scores.remove(member);
        }
        return true;
    }

    public Integer rank(String member) {
        Double score = score(member);
        if (score == null) {
            return null;
        }
        if (listpack == null) {
            return skiplist.rank(member, score);
        }
        List<Skiplist.Entry> entries = listpackEntries();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).member().equals(member)) {
                return i;
            }
        }
        return null;
    }

    public List<Skiplist.Entry> rangeByRank(long start, long stop) {
        int size = size();
        long from = start < 0 ? Math.max(0, size + start) : start;
        long to = stop < 0 ? size + stop : Math.min(stop, size - 1L);
        if (from > to || from >= size) {
            return List.of();
        }
        if (listpack != null) {
            return listpackEntries().subList((int) from, (int) to + 1);
        }
        return skiplist.rangeByRank((int) from, (int) to);
    }

    public List<Skiplist.Entry> rangeByScore(ScoreRange range) {
        if (listpack != null) {
            return listpackEntries().stream().filter(entry -> range.contains(entry.score())).toList();
        }
        return skiplist.rangeByScore(range);
    }

    public List<Skiplist.Entry> entries() {
        return listpack != null ? listpackEntries() : skiplist.entries();
    }

    private List<Skiplist.Entry> listpackEntries() {
        List<String> flat = listpack.values();
        List<Skiplist.Entry> entries = new ArrayList<>(flat.size() / 2);
        for (int i = 0; i < flat.size(); i += 2) {
            entries.add(new Skiplist.Entry(flat.get(i), Scores.parse(flat.get(i + 1))));
        }
        return entries;
    }

    private void rebuildListpack(List<Skiplist.Entry> entries) {
        Listpack rebuilt = new Listpack();
        for (Skiplist.Entry entry : entries) {
            rebuilt.pushTail(entry.member());
            rebuilt.pushTail(Scores.format(entry.score()));
        }
        listpack = rebuilt;
    }

    private void convertToSkiplist() {
        skiplist = new Skiplist(random);
        scores = new HashMap<>();
        for (Skiplist.Entry entry : listpackEntries()) {
            skiplist.insert(entry.member(), entry.score());
            scores.put(entry.member(), entry.score());
        }
        listpack = null;
    }
}
