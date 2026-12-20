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

    private final Map<String, RedisObject> data = new HashMap<>();
    private final ExpiringKeys expiringKeys = new ExpiringKeys();
    private final InstantSource clock;
    private final RandomGenerator random;
    private final int keysLimit;

    public Store(InstantSource clock, RandomGenerator random, int keysLimit) {
        this.clock = clock;
        this.random = random;
        this.keysLimit = keysLimit;
    }

    public void put(String key, RedisObject object) {
        if (!data.containsKey(key) && data.size() >= keysLimit) {
            evictFirst();
        }
        data.put(key, object);
        if (object.hasExpiry()) {
            expiringKeys.add(key);
        } else {
            expiringKeys.remove(key);
        }
    }

    public RedisObject get(String key) {
        RedisObject object = data.get(key);
        if (object != null && object.isExpiredAt(clock.millis())) {
            remove(key);
            return null;
        }
        return object;
    }

    public boolean delete(String key) {
        if (get(key) == null) {
            return false;
        }
        remove(key);
        return true;
    }

    public int size() {
        return data.size();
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

    private void evictFirst() {
        Iterator<String> keys = data.keySet().iterator();
        if (keys.hasNext()) {
            remove(keys.next());
        }
    }

    private void remove(String key) {
        data.remove(key);
        expiringKeys.remove(key);
    }
}
