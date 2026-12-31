package com.myredis.core;

import java.time.InstantSource;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.random.RandomGenerator;

public final class Store {

    static final int SAMPLE_SIZE = 20;
    static final double RESAMPLE_IF_EXPIRED_FRACTION_AT_LEAST = 0.25;
    static final long ACTIVE_EXPIRY_TIME_BUDGET_MILLIS = 25;
    static final int LRU_SAMPLES = 5;
    static final int EVICTION_POOL_SIZE = 16;

    private final Map<String, RedisObject> data = new HashMap<>();
    private final RandomKeySet allKeys = new RandomKeySet();
    private final RandomKeySet expiringKeys = new RandomKeySet();
    private final EvictionPool evictionPool = new EvictionPool(EVICTION_POOL_SIZE);
    private final Map<String, Set<Transaction>> watchers = new HashMap<>();
    private Consumer<String> onExpiredOrEvicted = key -> {};
    private final InstantSource clock;
    private final RandomGenerator random;
    private final int keysLimit;
    private EvictionPolicy evictionPolicy;
    private final double evictionRatio;

    public Store(InstantSource clock, RandomGenerator random, int keysLimit, EvictionPolicy evictionPolicy, double evictionRatio) {
        this.clock = clock;
        this.random = random;
        this.keysLimit = keysLimit;
        this.evictionPolicy = evictionPolicy;
        this.evictionRatio = evictionRatio;
    }

    public void put(String key, RedisObject object) {
        RedisObject old = data.get(key);
        if (old == null && data.size() >= keysLimit) {
            evict();
        }
        if (evictionPolicy == EvictionPolicy.ALLKEYS_LFU) {
            long now = clock.millis();
            object.touch(old == null ? Lfu.initial(now) : old.lastAccessedStamp());
        } else {
            object.touch(nowStamp());
        }
        evictionPool.forget(key);
        data.put(key, object);
        allKeys.add(key);
        if (object.hasExpiry()) {
            expiringKeys.add(key);
        } else {
            expiringKeys.remove(key);
        }
    }

    public RedisObject get(String key) {
        RedisObject object = peek(key);
        if (object != null) {
            object.touch(evictionPolicy == EvictionPolicy.ALLKEYS_LFU
                    ? Lfu.touched(object.lastAccessedStamp(), clock.millis(), random)
                    : nowStamp());
            evictionPool.forget(key);
        }
        return object;
    }

    public RedisObject peek(String key) {
        RedisObject object = data.get(key);
        if (object != null && object.isExpiredAt(clock.millis())) {
            removeAndAnnounce(key);
            return null;
        }
        return object;
    }

    public void onExpiredOrEvicted(Consumer<String> listener) {
        this.onExpiredOrEvicted = listener;
    }

    public void watch(String key, Transaction transaction) {
        if (transaction.isWatching(key)) {
            return;
        }
        transaction.watch(key, peek(key) != null);
        watchers.computeIfAbsent(key, k -> new HashSet<>()).add(transaction);
    }

    public void unwatchAll(Transaction transaction) {
        for (String key : transaction.watched()) {
            Set<Transaction> watching = watchers.get(key);
            if (watching != null) {
                watching.remove(transaction);
                if (watching.isEmpty()) {
                    watchers.remove(key);
                }
            }
        }
        transaction.clearWatches();
    }

    public void signalModified(String key) {
        Set<Transaction> watching = watchers.get(key);
        if (watching != null) {
            watching.forEach(Transaction::markDirty);
        }
    }

    public boolean hasExpired(String key) {
        RedisObject object = data.get(key);
        return object != null && object.isExpiredAt(clock.millis());
    }

    int watchedKeyCount() {
        return watchers.size();
    }

    public int idleSeconds(String key) {
        return LruClock.idleSeconds(nowStamp(), data.get(key).lastAccessedStamp());
    }

    public int frequency(String key) {
        return Lfu.counter(data.get(key).lastAccessedStamp(), clock.millis());
    }

    public EvictionPolicy evictionPolicy() {
        return evictionPolicy;
    }

    public void setEvictionPolicy(EvictionPolicy policy) {
        this.evictionPolicy = policy;
    }

    public boolean delete(String key) {
        if (peek(key) == null) {
            return false;
        }
        remove(key);
        return true;
    }

    public int size() {
        return data.size();
    }

    public int expiringKeyCount() {
        return expiringKeys.size();
    }

    public void forEachLive(BiConsumer<String, RedisObject> action) {
        long now = clock.millis();
        data.forEach((key, object) -> {
            if (!object.isExpiredAt(now)) {
                action.accept(key, object);
            }
        });
    }

    public int deleteExpiredKeys() {
        long deadline = clock.millis() + ACTIVE_EXPIRY_TIME_BUDGET_MILLIS;
        int totalDeleted = 0;
        while (expiringKeys.size() > 0) {
            int sampled = Math.min(SAMPLE_SIZE, expiringKeys.size());
            int deleted = 0;
            long now = clock.millis();
            for (int i = 0; i < sampled && expiringKeys.size() > 0; i++) {
                String key = expiringKeys.randomKey(random);
                if (data.get(key).isExpiredAt(now)) {
                    removeAndAnnounce(key);
                    deleted++;
                }
            }
            totalDeleted += deleted;
            boolean mostlyAlive = deleted < sampled * RESAMPLE_IF_EXPIRED_FRACTION_AT_LEAST;
            if (mostlyAlive || clock.millis() >= deadline) {
                break;
            }
        }
        return totalDeleted;
    }

    private void evict() {
        switch (evictionPolicy) {
            case SIMPLE_FIRST -> evictFirst();
            case ALLKEYS_RANDOM -> evictAllKeysRandom();
            case ALLKEYS_LRU, ALLKEYS_LFU -> evictFromPool();
        }
    }

    private void evictFromPool() {
        int toEvict = Math.max(1, (int) (keysLimit * evictionRatio));
        for (int i = 0; i < toEvict && allKeys.size() > 0; i++) {
            sampleIntoEvictionPool();
            String idlest = evictionPool.popIdlest();
            if (idlest == null) {
                return;
            }
            removeAndAnnounce(idlest);
        }
    }

    private void sampleIntoEvictionPool() {
        int now = nowStamp();
        if (allKeys.size() <= LRU_SAMPLES) {
            for (int i = 0; i < allKeys.size(); i++) {
                offerToEvictionPool(allKeys.keyAt(i), now);
            }
            return;
        }
        for (int i = 0; i < LRU_SAMPLES; i++) {
            offerToEvictionPool(allKeys.randomKey(random), now);
        }
    }

    private void offerToEvictionPool(String key, int now) {
        int stamp = data.get(key).lastAccessedStamp();
        if (evictionPolicy == EvictionPolicy.ALLKEYS_LFU) {
            evictionPool.offerScore(key, Lfu.MAX_COUNTER - Lfu.counter(stamp, clock.millis()));
        } else {
            evictionPool.offer(key, stamp, now);
        }
    }

    private int nowStamp() {
        return LruClock.stamp(clock.millis());
    }

    private void evictAllKeysRandom() {
        int toEvict = Math.max(1, (int) (keysLimit * evictionRatio));
        for (int i = 0; i < toEvict && allKeys.size() > 0; i++) {
            removeAndAnnounce(allKeys.randomKey(random));
        }
    }

    private void evictFirst() {
        Iterator<String> keys = data.keySet().iterator();
        if (keys.hasNext()) {
            removeAndAnnounce(keys.next());
        }
    }

    private void removeAndAnnounce(String key) {
        remove(key);
        onExpiredOrEvicted.accept(key);
    }

    private void remove(String key) {
        signalModified(key);
        data.remove(key);
        allKeys.remove(key);
        expiringKeys.remove(key);
        evictionPool.forget(key);
    }
}
