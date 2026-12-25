package com.myredis.core;

public final class LruClock {

    public static final int MAX = (1 << 24) - 1;

    private LruClock() {}

    public static int stamp(long epochMillis) {
        return (int) ((epochMillis / 1000) & MAX);
    }

    public static int idleSeconds(int nowStamp, int lastAccessedStamp) {
        if (nowStamp >= lastAccessedStamp) {
            return nowStamp - lastAccessedStamp;
        }
        return (MAX - lastAccessedStamp) + nowStamp + 1;
    }
}
