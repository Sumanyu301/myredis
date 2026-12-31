package com.myredis.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class Transaction {

    private boolean active;
    private boolean aborted;
    private boolean dirty;
    private final List<RedisCmd> queued = new ArrayList<>();
    private final Set<String> watched = new LinkedHashSet<>();
    private final Set<String> aliveWhenWatched = new HashSet<>();

    boolean isActive() {
        return active;
    }

    boolean isAborted() {
        return aborted;
    }

    void begin() {
        active = true;
    }

    void queue(RedisCmd cmd) {
        queued.add(cmd);
    }

    void abort() {
        aborted = true;
    }

    List<RedisCmd> queued() {
        return List.copyOf(queued);
    }

    void reset() {
        active = false;
        aborted = false;
        queued.clear();
    }

    boolean isWatching(String key) {
        return watched.contains(key);
    }

    void watch(String key, boolean alive) {
        watched.add(key);
        if (alive) {
            aliveWhenWatched.add(key);
        }
    }

    Set<String> watched() {
        return Set.copyOf(watched);
    }

    Set<String> aliveWhenWatched() {
        return Set.copyOf(aliveWhenWatched);
    }

    void markDirty() {
        dirty = true;
    }

    boolean isDirty() {
        return dirty;
    }

    void clearWatches() {
        watched.clear();
        aliveWhenWatched.clear();
        dirty = false;
    }
}
