package com.myredis.server;

import java.util.Arrays;

final class QueryBuffer {

    private byte[] pending = new byte[0];

    void append(byte[] chunk, int length) {
        byte[] combined = Arrays.copyOf(pending, pending.length + length);
        System.arraycopy(chunk, 0, combined, pending.length, length);
        pending = combined;
    }

    byte[] bytes() {
        return pending;
    }

    void discard(int count) {
        pending = Arrays.copyOfRange(pending, count, pending.length);
    }

    int size() {
        return pending.length;
    }
}
