package com.myredis.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class Dict<K, V> {

    static final int INITIAL_SIZE = 4;
    static final int EMPTY_BUCKETS_VISITED_PER_STEP = 10;
    static final int SHRINK_BELOW_PERCENT = 10;

    private static final class Entry<K, V> {
        final K key;
        V value;
        Entry<K, V> next;

        Entry(K key, V value, Entry<K, V> next) {
            this.key = key;
            this.value = value;
            this.next = next;
        }
    }

    @SuppressWarnings("unchecked")
    private final Entry<K, V>[][] tables = new Entry[2][];
    private final int[] used = new int[2];
    private int rehashIndex = -1;

    int size() {
        return used[0] + used[1];
    }

    boolean isRehashing() {
        return rehashIndex != -1;
    }

    int rehashIndex() {
        return rehashIndex;
    }

    int tableSize(int table) {
        return tables[table] == null ? 0 : tables[table].length;
    }

    V get(K key) {
        rehashStepIfRehashing();
        Entry<K, V> entry = find(key);
        return entry == null ? null : entry.value;
    }

    V put(K key, V value) {
        rehashStepIfRehashing();
        Entry<K, V> existing = find(key);
        if (existing != null) {
            V old = existing.value;
            existing.value = value;
            return old;
        }
        expandIfNeeded();
        int table = isRehashing() ? 1 : 0;
        int bucket = bucketOf(key, tables[table].length);
        tables[table][bucket] = new Entry<>(key, value, tables[table][bucket]);
        used[table]++;
        return null;
    }

    V remove(K key) {
        rehashStepIfRehashing();
        for (int table = 0; table <= (isRehashing() ? 1 : 0); table++) {
            if (tables[table] == null) {
                continue;
            }
            int bucket = bucketOf(key, tables[table].length);
            Entry<K, V> previous = null;
            for (Entry<K, V> e = tables[table][bucket]; e != null; previous = e, e = e.next) {
                if (e.key.equals(key)) {
                    if (previous == null) {
                        tables[table][bucket] = e.next;
                    } else {
                        previous.next = e.next;
                    }
                    used[table]--;
                    shrinkIfNeeded();
                    return e.value;
                }
            }
        }
        return null;
    }

    List<Map.Entry<K, V>> entries() {
        List<Map.Entry<K, V>> entries = new ArrayList<>(size());
        for (int table = 0; table < 2; table++) {
            if (tables[table] == null) {
                continue;
            }
            for (Entry<K, V> head : tables[table]) {
                for (Entry<K, V> e = head; e != null; e = e.next) {
                    entries.add(Map.entry(e.key, e.value));
                }
            }
        }
        return entries;
    }

    boolean rehashStep() {
        if (!isRehashing()) {
            return false;
        }
        int emptyVisits = EMPTY_BUCKETS_VISITED_PER_STEP;
        while (tables[0][rehashIndex] == null) {
            rehashIndex++;
            if (rehashIndex == tables[0].length) {
                finishRehash();
                return false;
            }
            if (--emptyVisits == 0) {
                return true;
            }
        }
        Entry<K, V> e = tables[0][rehashIndex];
        while (e != null) {
            Entry<K, V> next = e.next;
            int bucket = bucketOf(e.key, tables[1].length);
            e.next = tables[1][bucket];
            tables[1][bucket] = e;
            used[0]--;
            used[1]++;
            e = next;
        }
        tables[0][rehashIndex] = null;
        rehashIndex++;
        if (used[0] == 0) {
            finishRehash();
            return false;
        }
        return true;
    }

    private void rehashStepIfRehashing() {
        if (isRehashing()) {
            rehashStep();
        }
    }

    private Entry<K, V> find(K key) {
        for (int table = 0; table <= (isRehashing() ? 1 : 0); table++) {
            if (tables[table] == null) {
                continue;
            }
            for (Entry<K, V> e = tables[table][bucketOf(key, tables[table].length)]; e != null; e = e.next) {
                if (e.key.equals(key)) {
                    return e;
                }
            }
        }
        return null;
    }

    private void expandIfNeeded() {
        if (isRehashing()) {
            return;
        }
        if (tables[0] == null) {
            tables[0] = newTable(INITIAL_SIZE);
            return;
        }
        if (used[0] >= tables[0].length) {
            startRehash(nextPowerOfTwo(used[0] + 1));
        }
    }

    private void shrinkIfNeeded() {
        if (isRehashing() || tables[0] == null || tables[0].length <= INITIAL_SIZE) {
            return;
        }
        if ((long) used[0] * 100 / tables[0].length < SHRINK_BELOW_PERCENT) {
            startRehash(Math.max(INITIAL_SIZE, nextPowerOfTwo(used[0])));
        }
    }

    private void startRehash(int newSize) {
        tables[1] = newTable(newSize);
        rehashIndex = 0;
    }

    private void finishRehash() {
        tables[0] = tables[1];
        used[0] = used[1];
        tables[1] = null;
        used[1] = 0;
        rehashIndex = -1;
    }

    @SuppressWarnings("unchecked")
    private static <K, V> Entry<K, V>[] newTable(int size) {
        return new Entry[size];
    }

    private static int nextPowerOfTwo(int n) {
        int size = INITIAL_SIZE;
        while (size < n) {
            size <<= 1;
        }
        return size;
    }

    private static int bucketOf(Object key, int tableSize) {
        int h = key.hashCode();
        h ^= h >>> 16;
        h *= 0x85EBCA6B;
        h ^= h >>> 13;
        h *= 0xC2B2AE35;
        h ^= h >>> 16;
        return h & (tableSize - 1);
    }
}
