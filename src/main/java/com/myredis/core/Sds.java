package com.myredis.core;

import java.util.Arrays;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

final class Sds {

    static final int MAX_PREALLOC = 1024 * 1024;
    static final long MAX_STRING_BYTES = 512L * 1024 * 1024;

    private byte[] buffer;
    private int length;

    Sds(String initial) {
        this.buffer = initial.getBytes(ISO_8859_1);
        this.length = buffer.length;
    }

    Sds(byte[] initial) {
        this.buffer = initial.clone();
        this.length = initial.length;
    }

    byte[] toBytes() {
        return Arrays.copyOf(buffer, length);
    }

    int length() {
        return length;
    }

    int alloc() {
        return buffer.length;
    }

    int available() {
        return buffer.length - length;
    }

    String headerType() {
        if (alloc() < 1 << 8) {
            return "sdshdr8";
        }
        if (alloc() < 1 << 16) {
            return "sdshdr16";
        }
        return "sdshdr32";
    }

    int headerBytes() {
        return switch (headerType()) {
            case "sdshdr8" -> 3;
            case "sdshdr16" -> 5;
            default -> 9;
        };
    }

    void append(String suffix) {
        byte[] more = suffix.getBytes(ISO_8859_1);
        makeRoomFor(more.length);
        System.arraycopy(more, 0, buffer, length, more.length);
        length += more.length;
    }

    @Override
    public String toString() {
        return new String(buffer, 0, length, ISO_8859_1);
    }

    private void makeRoomFor(int extra) {
        if (available() >= extra) {
            return;
        }
        long needed = (long) length + extra;
        long grown = needed < MAX_PREALLOC ? needed * 2 : needed + MAX_PREALLOC;
        buffer = Arrays.copyOf(buffer, (int) Math.min(grown, Integer.MAX_VALUE - 8));
    }
}
