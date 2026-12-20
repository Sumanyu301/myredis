package com.myredis.core;

import java.time.Instant;
import java.time.InstantSource;

public final class ManualClock implements InstantSource {

    private long nowMillis = 1_000_000;

    public void advanceMillis(long millis) {
        nowMillis += millis;
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(nowMillis);
    }

    @Override
    public long millis() {
        return nowMillis;
    }
}
