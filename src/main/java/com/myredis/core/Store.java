package com.myredis.core;

import java.time.InstantSource;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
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
    private final InstantSource clock;
    private final RandomGenerator random;
    private final int keysLimit;
    private final EvictionPolicy evictionPolicy;
    private final double evictionRatio;

    public Store(InstantSource clock, RandomGenerator random, int keysLimit, EvictionPolicy evictionPolicy, double evictionRatio) {
        this.clock = clock;
        this.random = random;
        this.keysLimit = keysLimit;
        this.evictionPolicy = evictionPolicy;
        this.evictionRatio = evictionRatio;
    }

    public void put(String key, RedisObject object) {
        if (!data.containsKey(key) && data.size() >= keysLimit) {
            evict();
        }
        object.touch(nowStamp());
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
            object.touch(nowStamp());
            evictionPool.forget(key);
        }
        return object;
    }

    public RedisObject peek(String key) {
        RedisObject object = data.get(key);
        if (object != null && object.isExpiredAt(clock.millis())) {
            remove(key);
            return null;
        }
        return object;
    }

    public int idleSeconds(String key) {
        return LruClock.idleSeconds(nowStamp(), data.get(key).lastAccessedStamp());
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
                    remove(key);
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
            case ALLKEYS_LRU -> evictAllKeysLru();
        }
    }

    private void evictAllKeysLru() {
        int toEvict = Math.max(1, (int) (keysLimit * evictionRatio));
        for (int i = 0; i < toEvict && allKeys.size() > 0; i++) {
            sampleIntoEvictionPool();
            String idlest = evictionPool.popIdlest();
            if (idlest == null) {
                return;
            }
            remove(idlest);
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
        evictionPool.offer(key, data.get(key).lastAccessedStamp(), now);
    }

    private int nowStamp() {
        return LruClock.stamp(clock.millis());
    }

    private void evictAllKeysRandom() {
        int toEvict = Math.max(1, (int) (keysLimit * evictionRatio));
        for (int i = 0; i < toEvict && allKeys.size() > 0; i++) {
            remove(allKeys.randomKey(random));
        }
    }

    private void evictFirst() {
        Iterator<String> keys = data.keySet().iterator();
        if (keys.hasNext()) {
            remove(keys.next());
        }
    }

    private void remove(String key) {
        data.remove(key);
        allKeys.remove(key);
        expiringKeys.remove(key);
        evictionPool.forget(key);
    }
}
