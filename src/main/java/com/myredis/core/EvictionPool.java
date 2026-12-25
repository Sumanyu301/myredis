package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

final class EvictionPool {

    private record Candidate(String key, int lastAccessedStamp) {}

    private final int capacity;
    private final List<Candidate> leastIdleFirst = new ArrayList<>();

    EvictionPool(int capacity) {
        this.capacity = capacity;
    }

    void offer(String key, int lastAccessedStamp, int nowStamp) {
        if (contains(key)) {
            return;
        }
        int idle = LruClock.idleSeconds(nowStamp, lastAccessedStamp);
        boolean full = leastIdleFirst.size() == capacity;
        if (full && idle <= idleOf(leastIdleFirst.get(0), nowStamp)) {
            return;
        }
        int position = 0;
        while (position < leastIdleFirst.size() && idleOf(leastIdleFirst.get(position), nowStamp) < idle) {
            position++;
        }
        leastIdleFirst.add(position, new Candidate(key, lastAccessedStamp));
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

    private static int idleOf(Candidate candidate, int nowStamp) {
        return LruClock.idleSeconds(nowStamp, candidate.lastAccessedStamp());
    }
}
