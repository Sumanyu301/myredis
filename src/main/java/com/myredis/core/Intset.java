package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

final class Intset {

    static final int HEADER_BYTES = 8;

    private byte[] bytes = new byte[HEADER_BYTES];

    Intset() {
        writeLittleEndian(0, Short.BYTES, 4);
    }

    int width() {
        return (int) readLittleEndian(0, 4);
    }

    int size() {
        return (int) readLittleEndian(4, 4);
    }

    int totalBytes() {
        return bytes.length;
    }

    byte[] bytes() {
        return bytes.clone();
    }

    boolean contains(long value) {
        return widthFor(value) <= width() && search(value) >= 0;
    }

    boolean add(long value) {
        if (widthFor(value) > width()) {
            upgradeAndAdd(value);
            return true;
        }
        int found = search(value);
        if (found >= 0) {
            return false;
        }
        int at = -found - 1;
        int width = width();
        byte[] grown = new byte[bytes.length + width];
        int offset = HEADER_BYTES + at * width;
        System.arraycopy(bytes, 0, grown, 0, offset);
        System.arraycopy(bytes, offset, grown, offset + width, bytes.length - offset);
        bytes = grown;
        writeAt(at, value, width);
        writeLittleEndian(4, size() + 1, 4);
        return true;
    }

    boolean remove(long value) {
        if (widthFor(value) > width()) {
            return false;
        }
        int at = search(value);
        if (at < 0) {
            return false;
        }
        int width = width();
        byte[] shrunk = new byte[bytes.length - width];
        int offset = HEADER_BYTES + at * width;
        System.arraycopy(bytes, 0, shrunk, 0, offset);
        System.arraycopy(bytes, offset + width, shrunk, offset, bytes.length - offset - width);
        bytes = shrunk;
        writeLittleEndian(4, size() - 1, 4);
        return true;
    }

    List<Long> values() {
        List<Long> values = new ArrayList<>(size());
        for (int i = 0; i < size(); i++) {
            values.add(valueAt(i, width()));
        }
        return values;
    }

    static int widthFor(long value) {
        if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            return Short.BYTES;
        }
        if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
            return Integer.BYTES;
        }
        return Long.BYTES;
    }

    private void upgradeAndAdd(long value) {
        int oldWidth = width();
        int newWidth = widthFor(value);
        int count = size();
        int shift = value < 0 ? 1 : 0;
        byte[] old = bytes;
        bytes = new byte[HEADER_BYTES + (count + 1) * newWidth];
        for (int i = count - 1; i >= 0; i--) {
            writeAt(i + shift, valueAt(old, i, oldWidth), newWidth);
        }
        writeAt(value < 0 ? 0 : count, value, newWidth);
        writeLittleEndian(0, newWidth, 4);
        writeLittleEndian(4, count + 1, 4);
    }

    private int search(long value) {
        int low = 0;
        int high = size() - 1;
        int width = width();
        while (low <= high) {
            int mid = (low + high) >>> 1;
            long current = valueAt(mid, width);
            if (current < value) {
                low = mid + 1;
            } else if (current > value) {
                high = mid - 1;
            } else {
                return mid;
            }
        }
        return -(low + 1);
    }

    private long valueAt(int index, int width) {
        return valueAt(bytes, index, width);
    }

    private static long valueAt(byte[] data, int index, int width) {
        int at = HEADER_BYTES + index * width;
        long value = 0;
        for (int i = width - 1; i >= 0; i--) {
            value = (value << 8) | (data[at + i] & 0xFF);
        }
        int unusedBits = 64 - width * 8;
        return (value << unusedBits) >> unusedBits;
    }

    private void writeAt(int index, long value, int width) {
        int at = HEADER_BYTES + index * width;
        for (int i = 0; i < width; i++) {
            bytes[at + i] = (byte) (value >>> (8 * i));
        }
    }

    private long readLittleEndian(int at, int width) {
        long value = 0;
        for (int i = width - 1; i >= 0; i--) {
            value = (value << 8) | (bytes[at + i] & 0xFF);
        }
        return value;
    }

    private void writeLittleEndian(int at, long value, int width) {
        for (int i = 0; i < width; i++) {
            bytes[at + i] = (byte) (value >>> (8 * i));
        }
    }
}
