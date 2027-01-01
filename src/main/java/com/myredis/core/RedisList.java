package com.myredis.core;

import java.util.List;

public final class RedisList {

    public static final int DEFAULT_MAX_LISTPACK_BYTES = 8 * 1024;

    private final int maxListpackBytes;
    private Listpack listpack = new Listpack();
    private Quicklist quicklist;

    RedisList(int maxListpackBytes) {
        this.maxListpackBytes = maxListpackBytes;
    }

    int encoding() {
        return quicklist == null ? TypeEncoding.ENCODING_LISTPACK : TypeEncoding.ENCODING_QUICKLIST;
    }

    int size() {
        return quicklist == null ? listpack.size() : quicklist.size();
    }

    int nodeCount() {
        return quicklist == null ? 1 : quicklist.nodeCount();
    }

    void pushHead(String value) {
        pushAll(List.of(value), true);
    }

    void pushTail(String value) {
        pushAll(List.of(value), false);
    }

    void pushAll(List<String> values, boolean head) {
        growIntoQuicklistIfTooBig(values);
        for (String value : values) {
            if (quicklist == null) {
                if (head) {
                    listpack.pushHead(value);
                } else {
                    listpack.pushTail(value);
                }
            } else if (head) {
                quicklist.pushHead(value);
            } else {
                quicklist.pushTail(value);
            }
        }
    }

    String popHead() {
        String value = quicklist == null ? listpack.popHead() : quicklist.popHead();
        shrinkBackToListpackIfSmall();
        return value;
    }

    String popTail() {
        String value = quicklist == null ? listpack.popTail() : quicklist.popTail();
        shrinkBackToListpackIfSmall();
        return value;
    }

    public List<String> values() {
        return quicklist == null ? listpack.values() : quicklist.values();
    }

    List<String> range(long start, long stop) {
        int size = size();
        long from = start < 0 ? Math.max(0, size + start) : start;
        long to = stop < 0 ? size + stop : Math.min(stop, size - 1L);
        if (from > to || from >= size) {
            return List.of();
        }
        if (quicklist != null) {
            return quicklist.range((int) from, (int) to);
        }
        return listpack.values().subList((int) from, (int) to + 1);
    }

    private void growIntoQuicklistIfTooBig(List<String> values) {
        if (quicklist == null) {
            long addedBytes = 0;
            for (String value : values) {
                addedBytes += value.length();
            }
            if (listpack.totalBytes() + addedBytes <= maxListpackBytes) {
                return;
            }
            quicklist = Quicklist.wrapping(listpack, maxListpackBytes);
            listpack = null;
        }
    }

    private void shrinkBackToListpackIfSmall() {
        if (quicklist == null) {
            return;
        }
        Listpack only = quicklist.soleListpackIfAtMost(maxListpackBytes / 2);
        if (only != null) {
            listpack = only;
            quicklist = null;
        }
    }
}
