package com.myredis.core;

import java.util.HashMap;
import java.util.Map;

public final class Store {

    private final Map<String, RedisObject> data = new HashMap<>();

    public void put(String key, RedisObject object) {
        data.put(key, object);
    }

    public RedisObject get(String key) {
        return data.get(key);
    }
}
