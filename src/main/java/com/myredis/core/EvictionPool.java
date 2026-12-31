package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

final class EvictionPool {

    private record Candidate(String key, long score) {}

    private final int capacity;
    private final List<Candidate> leastIdleFirst = new ArrayList<>();

    EvictionPool(int capacity) {
        this.capacity = capacity;
    }

    void offer(String key, int lastAccessedStamp, int nowStamp) {
        offerScore(key, LruClock.idleSeconds(nowStamp, lastAccessedStamp));
    }

    void offerScore(String key, long score) {
        if (contains(key)) {
            return;
        }
        boolean full = leastIdleFirst.size() == capacity;
        if (full && score <= leastIdleFirst.get(0).score()) {
            return;
        }
        int position = 0;
        while (position < leastIdleFirst.size() && leastIdleFirst.get(position).score() < score) {
            position++;
        }
        leastIdleFirst.add(position, new Candidate(key, score));
        if (leastIdleFirst.size() > capacity) {
            leastIdleFirst.remove(0);
        }
    }

    String popIdlest() {
        if (leastIdleFirst.isEmpty()) {
            return null;
        }
        return leastIdleFirst.remove(leastIdleFirst.size() - 1).key();
    }

    void forget(String key) {
        leastIdleFirst.removeIf(candidate -> candidate.key().equals(key));
    }

    int size() {
        return leastIdleFirst.size();
    }

    private boolean contains(String key) {
        for (Candidate candidate : leastIdleFirst) {
            if (candidate.key().equals(key)) {
                return true;
            }
        }
        return false;
    }
}
