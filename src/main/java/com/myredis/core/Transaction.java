package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

public final class Transaction {

    private boolean active;
    private boolean aborted;
    private final List<RedisCmd> queued = new ArrayList<>();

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
}
