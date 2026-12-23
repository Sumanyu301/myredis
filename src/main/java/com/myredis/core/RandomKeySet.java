package com.myredis.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

final class RandomKeySet {

    private final List<String> keys = new ArrayList<>();
    private final Map<String, Integer> positions = new HashMap<>();

    void add(String key) {
        if (positions.containsKey(key)) {
            return;
        }
        positions.put(key, keys.size());
        keys.add(key);
    }

    void remove(String key) {
        Integer position = positions.remove(key);
        if (position == null) {
            return;
        }
        String last = keys.remove(keys.size() - 1);
        if (position < keys.size()) {
            keys.set(position, last);
            positions.put(last, position);
        }
    }

    String randomKey(RandomGenerator random) {
        return keys.get(random.nextInt(keys.size()));
    }

    String keyAt(int index) {
        return keys.get(index);
    }

    int size() {
        return keys.size();
    }
}
