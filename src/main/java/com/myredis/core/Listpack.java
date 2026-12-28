package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

final class Listpack {

    static final int HEADER_BYTES = 6;
    static final int END = 0xFF;
    static final int EMPTY_BYTES = HEADER_BYTES + 1;

    private static final int ENCODING_7BIT_UINT_MAX = 127;
    private static final int ENCODING_6BIT_STR = 0x80;
    private static final int ENCODING_13BIT_INT = 0xC0;
    private static final int ENCODING_12BIT_STR = 0xE0;
    private static final int ENCODING_32BIT_STR = 0xF0;
    private static final int ENCODING_16BIT_INT = 0xF1;
    private static final int ENCODING_24BIT_INT = 0xF2;
    private static final int ENCODING_32BIT_INT = 0xF3;
    private static final int ENCODING_64BIT_INT = 0xF4;

    private byte[] bytes;

    Listpack() {
        bytes = new byte[EMPTY_BYTES];
        writeHeader(EMPTY_BYTES, 0);
        bytes[HEADER_BYTES] = (byte) END;
    }

    int totalBytes() {
        return readLittleEndian(bytes, 0, 4);
    }

    int size() {
        return readLittleEndian(bytes, 4, 2);
    }

    boolean isEmpty() {
        return size() == 0;
    }

    byte[] bytes() {
        return bytes.clone();
    }

    void pushHead(String value) {
        insert(HEADER_BYTES, encodeEntry(value));
    }

    void pushTail(String value) {
        insert(totalBytes() - 1, encodeEntry(value));
    }

    String popHead() {
        if (isEmpty()) {
            return null;
        }
        String value = valueAt(HEADER_BYTES);
        remove(HEADER_BYTES, entryBytes(HEADER_BYTES));
        return value;
    }

    String popTail() {
        if (isEmpty()) {
            return null;
        }
        int last = lastEntry();
        String value = valueAt(last);
        remove(last, entryBytes(last));
        return value;
    }

    boolean removeFirst(String value) {
        for (int p = HEADER_BYTES; (bytes[p] & 0xFF) != END; p += entryBytes(p)) {
            if (valueAt(p).equals(value)) {
                remove(p, entryBytes(p));
                return true;
            }
        }
        return false;
    }

    List<String> values() {
        List<String> values = new ArrayList<>(size());
        for (int p = HEADER_BYTES; (bytes[p] & 0xFF) != END; p += entryBytes(p)) {
            values.add(valueAt(p));
        }
        return values;
    }

    List<String> valuesBackwards() {
        List<String> values = new ArrayList<>(size());
        for (int p = isEmpty() ? -1 : lastEntry(); p >= 0; p = previousEntry(p)) {
            values.add(valueAt(p));
        }
        return values;
    }

    static int entryBytes(String value) {
        return encodeEntry(value).length;
    }

    private int lastEntry() {
        return previousEntry(totalBytes() - 1);
    }

    private int previousEntry(int p) {
        if (p == HEADER_BYTES) {
            return -1;
        }
        int encodedLength = decodeBacklen(bytes, p - 1);
        return p - backlenBytes(encodedLength) - encodedLength;
    }

    private int entryBytes(int p) {
        int encodedLength = encodedLength(p);
        return encodedLength + backlenBytes(encodedLength);
    }

    private void insert(int at, byte[] entry) {
        byte[] grown = new byte[bytes.length + entry.length];
        System.arraycopy(bytes, 0, grown, 0, at);
        System.arraycopy(entry, 0, grown, at, entry.length);
        System.arraycopy(bytes, at, grown, at + entry.length, bytes.length - at);
        int count = size() + 1;
        bytes = grown;
        writeHeader(grown.length, count);
    }

    private void remove(int at, int length) {
        byte[] shrunk = new byte[bytes.length - length];
        System.arraycopy(bytes, 0, shrunk, 0, at);
        System.arraycopy(bytes, at + length, shrunk, at, bytes.length - at - length);
        int count = size() - 1;
        bytes = shrunk;
        writeHeader(shrunk.length, count);
    }

    private void writeHeader(int totalBytes, int count) {
        writeLittleEndian(bytes, 0, totalBytes, 4);
        writeLittleEndian(bytes, 4, count, 2);
    }

    private int encodedLength(int p) {
        int first = bytes[p] & 0xFF;
        if ((first & 0x80) == 0) {
            return 1;
        }
        if ((first & 0xC0) == ENCODING_6BIT_STR) {
            return 1 + (first & 0x3F);
        }
        if ((first & 0xE0) == ENCODING_13BIT_INT) {
            return 2;
        }
        if ((first & 0xF0) == ENCODING_12BIT_STR) {
            return 2 + (((first & 0x0F) << 8) | (bytes[p + 1] & 0xFF));
        }
        return switch (first) {
            case ENCODING_16BIT_INT -> 3;
            case ENCODING_24BIT_INT -> 4;
            case ENCODING_32BIT_INT -> 5;
            case ENCODING_64BIT_INT -> 9;
            case ENCODING_32BIT_STR -> 5 + readLittleEndian(bytes, p + 1, 4);
            default -> throw new IllegalStateException("corrupt listpack entry 0x" + Integer.toHexString(first));
        };
    }

    private String valueAt(int p) {
        int first = bytes[p] & 0xFF;
        if ((first & 0x80) == 0) {
            return Integer.toString(first);
        }
        if ((first & 0xC0) == ENCODING_6BIT_STR) {
            return new String(bytes, p + 1, first & 0x3F, ISO_8859_1);
        }
        if ((first & 0xE0) == ENCODING_13BIT_INT) {
            int unsigned = ((first & 0x1F) << 8) | (bytes[p + 1] & 0xFF);
            return Integer.toString(unsigned >= 1 << 12 ? unsigned - (1 << 13) : unsigned);
        }
        if ((first & 0xF0) == ENCODING_12BIT_STR) {
            int length = ((first & 0x0F) << 8) | (bytes[p + 1] & 0xFF);
            return new String(bytes, p + 2, length, ISO_8859_1);
        }
        return switch (first) {
            case ENCODING_16BIT_INT -> Long.toString(readSigned(p + 1, 2));
            case ENCODING_24BIT_INT -> Long.toString(readSigned(p + 1, 3));
            case ENCODING_32BIT_INT -> Long.toString(readSigned(p + 1, 4));
            case ENCODING_64BIT_INT -> Long.toString(readSigned(p + 1, 8));
            case ENCODING_32BIT_STR -> new String(bytes, p + 5, readLittleEndian(bytes, p + 1, 4), ISO_8859_1);
            default -> throw new IllegalStateException("corrupt listpack entry 0x" + Integer.toHexString(first));
        };
    }

    private long readSigned(int at, int width) {
        long value = 0;
        for (int i = width - 1; i >= 0; i--) {
            value = (value << 8) | (bytes[at + i] & 0xFF);
        }
        int unusedBits = 64 - width * 8;
        return (value << unusedBits) >> unusedBits;
    }

    static byte[] encodeEntry(String value) {
        byte[] encoded = TypeEncoding.isCanonicalLong(value)
                ? encodeInteger(Long.parseLong(value))
                : encodeString(value.getBytes(ISO_8859_1));
        byte[] backlen = encodeBacklen(encoded.length);
        byte[] entry = new byte[encoded.length + backlen.length];
        System.arraycopy(encoded, 0, entry, 0, encoded.length);
        System.arraycopy(backlen, 0, entry, encoded.length, backlen.length);
        return entry;
    }

    private static byte[] encodeInteger(long value) {
        if (value >= 0 && value <= ENCODING_7BIT_UINT_MAX) {
            return new byte[] {(byte) value};
        }
        if (value >= -4096 && value <= 4095) {
            int unsigned = value < 0 ? (1 << 13) + (int) value : (int) value;
            return new byte[] {(byte) (ENCODING_13BIT_INT | (unsigned >> 8)), (byte) unsigned};
        }
        if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            return withTag(ENCODING_16BIT_INT, value, 2);
        }
        if (value >= -(1 << 23) && value <= (1 << 23) - 1) {
            return withTag(ENCODING_24BIT_INT, value, 3);
        }
        if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
            return withTag(ENCODING_32BIT_INT, value, 4);
        }
        return withTag(ENCODING_64BIT_INT, value, 8);
    }

    private static byte[] withTag(int tag, long value, int width) {
        byte[] out = new byte[1 + width];
        out[0] = (byte) tag;
        for (int i = 0; i < width; i++) {
            out[1 + i] = (byte) (value >> (8 * i));
        }
        return out;
    }

    private static byte[] encodeString(byte[] data) {
        int headerLength = data.length <= 63 ? 1 : data.length <= 4095 ? 2 : 5;
        byte[] out = new byte[headerLength + data.length];
        if (headerLength == 1) {
            out[0] = (byte) (ENCODING_6BIT_STR | data.length);
        } else if (headerLength == 2) {
            out[0] = (byte) (ENCODING_12BIT_STR | (data.length >> 8));
            out[1] = (byte) data.length;
        } else {
            out[0] = (byte) ENCODING_32BIT_STR;
            writeLittleEndian(out, 1, data.length, 4);
        }
        System.arraycopy(data, 0, out, headerLength, data.length);
        return out;
    }

    static byte[] encodeBacklen(int length) {
        int size = backlenBytes(length);
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            int shift = 7 * (size - 1 - i);
            int sevenBits = (length >> shift) & 0x7F;
            out[i] = (byte) (i == 0 ? sevenBits : sevenBits | 0x80);
        }
        return out;
    }

    static int decodeBacklen(byte[] data, int lastByte) {
        int value = 0;
        int shift = 0;
        for (int p = lastByte; ; p--) {
            value |= (data[p] & 0x7F) << shift;
            if ((data[p] & 0x80) == 0) {
                return value;
            }
            shift += 7;
        }
    }

    private static int backlenBytes(int length) {
        if (length <= 127) {
            return 1;
        }
        if (length < 16383) {
            return 2;
        }
        if (length < 2097151) {
            return 3;
        }
        if (length < 268435455) {
            return 4;
        }
        return 5;
    }

    private static int readLittleEndian(byte[] data, int at, int width) {
        int value = 0;
        for (int i = width - 1; i >= 0; i--) {
            value = (value << 8) | (data[at + i] & 0xFF);
        }
        return value;
    }

    private static void writeLittleEndian(byte[] data, int at, int value, int width) {
        for (int i = 0; i < width; i++) {
            data[at + i] = (byte) (value >> (8 * i));
        }
    }
}
