package com.myredis.core;

import java.time.InstantSource;
import java.util.HashMap;
import java.util.Map;

public final class Store {

    private final Map<String, RedisObject> data = new HashMap<>();
    private final InstantSource clock;

    public Store(InstantSource clock) {
        this.clock = clock;
    }

    public void put(String key, RedisObject object) {
        data.put(key, object);
    }

    public RedisObject get(String key) {
        RedisObject object = data.get(key);
        if (object != null && object.isExpiredAt(clock.millis())) {
            data.remove(key);
            return null;
        }
        return object;
    }

    public boolean delete(String key) {
        if (get(key) == null) {
            return false;
        }
        data.remove(key);
        return true;
    }

    public int size() {
        return data.size();
    }
}
