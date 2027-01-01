package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

final class HyperLogLog {

    static final int P = 14;
    static final int REGISTERS = 1 << P;
    static final int REGISTER_BITS = 6;
    static final int Q = 64 - P;
    static final int HEADER_BYTES = 16;
    static final int DENSE_BYTES = HEADER_BYTES + (REGISTERS * REGISTER_BITS + 7) / 8;
    static final int SPARSE_MAX_BYTES = 3000;
    static final int SPARSE_VAL_MAX_VALUE = 32;
    static final int SPARSE_VAL_MAX_RUN = 4;
    static final int SPARSE_ZERO_MAX_RUN = 64;
    static final int SPARSE_XZERO_MAX_RUN = 16384;
    private static final int CACHED_COUNT_OFFSET = 8;
    private static final int CACHED_COUNT_BYTES = 8;
    static final byte DENSE = 0;
    static final byte SPARSE = 1;
    static final long HASH_SEED = 0xadc83b19L;
    static final double ALPHA_INF = 0.721347520444481703680;

    private HyperLogLog() {
    }

    static byte[] empty() {
        byte[] registers = new byte[REGISTERS];
        return encodeSparse(registers);
    }

    static boolean isValid(byte[] bytes) {
        if (bytes.length < HEADER_BYTES || bytes[0] != 'H' || bytes[1] != 'Y' || bytes[2] != 'L' || bytes[3] != 'L') {
            return false;
        }
        if (bytes[4] == DENSE) {
            return bytes.length == DENSE_BYTES;
        }
        return bytes[4] == SPARSE;
    }

    static boolean isSparse(byte[] bytes) {
        return bytes[4] == SPARSE;
    }

    static byte[] registers(byte[] bytes) {
        if (!isSparse(bytes)) {
            return decodeDense(bytes);
        }
        byte[] registers = decodeSparse(bytes);
        if (registers == null) {
            throw new CorruptedException();
        }
        return registers;
    }

    static final class CorruptedException extends RuntimeException {
        CorruptedException() {
            super(null, null, false, false);
        }
    }

    static byte[] add(byte[] bytes, Iterable<String> elements, boolean[] changed) {
        byte[] registers = registers(bytes);
        boolean anyChange = false;
        for (String element : elements) {
            long hash = murmurHash64A(element.getBytes(ISO_8859_1), HASH_SEED);
            int index = (int) (hash & (REGISTERS - 1));
            int count = runLength(hash);
            if (count > registers[index]) {
                registers[index] = (byte) count;
                anyChange = true;
            }
        }
        changed[0] = anyChange;
        if (!anyChange) {
            return bytes;
        }
        byte[] updated = isSparse(bytes) ? encodeSparseOrDense(registers) : encodeDense(registers);
        markCachedCountStale(bytes, updated);
        return updated;
    }

    static byte[] encodeSparseOrDense(byte[] registers) {
        for (byte value : registers) {
            if (value > SPARSE_VAL_MAX_VALUE) {
                return encodeDense(registers);
            }
        }
        byte[] sparse = encodeSparse(registers);
        return sparse.length > SPARSE_MAX_BYTES ? encodeDense(registers) : sparse;
    }

    static long cachedCount(byte[] bytes) {
        if ((bytes[15] & 0x80) != 0) {
            return -1;
        }
        long count = 0;
        for (int i = 7; i >= 0; i--) {
            count = (count << 8) | (bytes[8 + i] & 0xFF);
        }
        return count;
    }

    static void storeCachedCount(byte[] bytes, long count) {
        for (int i = 0; i < 8; i++) {
            bytes[8 + i] = (byte) (count >>> (8 * i));
        }
    }

    static long count(byte[] registers) {
        int[] histogram = new int[64];
        for (byte value : registers) {
            histogram[value]++;
        }
        double m = REGISTERS;
        double z = m * tau((m - histogram[Q + 1]) / m);
        for (int j = Q; j >= 1; j--) {
            z += histogram[j];
            z *= 0.5;
        }
        z += m * sigma(histogram[0] / m);
        return Math.round(ALPHA_INF * m * m / z);
    }

    static void mergeInto(byte[] max, byte[] registers) {
        for (int i = 0; i < REGISTERS; i++) {
            if (registers[i] > max[i]) {
                max[i] = registers[i];
            }
        }
    }

    static int runLength(long hash) {
        hash >>>= P;
        hash |= 1L << Q;
        return Long.numberOfTrailingZeros(hash) + 1;
    }

    static byte[] encodeDense(byte[] registers) {
        byte[] bytes = header(DENSE, DENSE_BYTES);
        for (int i = 0; i < REGISTERS; i++) {
            int bitOffset = i * REGISTER_BITS;
            int at = HEADER_BYTES + bitOffset / 8;
            int shift = bitOffset & 7;
            int value = registers[i] & 0x3F;
            bytes[at] |= (byte) (value << shift);
            if (shift > 8 - REGISTER_BITS) {
                bytes[at + 1] |= (byte) (value >>> (8 - shift));
            }
        }
        return bytes;
    }

    static byte[] decodeDense(byte[] bytes) {
        byte[] registers = new byte[REGISTERS];
        for (int i = 0; i < REGISTERS; i++) {
            int bitOffset = i * REGISTER_BITS;
            int at = HEADER_BYTES + bitOffset / 8;
            int shift = bitOffset & 7;
            int value = (bytes[at] & 0xFF) >>> shift;
            if (shift > 8 - REGISTER_BITS) {
                value |= (bytes[at + 1] & 0xFF) << (8 - shift);
            }
            registers[i] = (byte) (value & 0x3F);
        }
        return registers;
    }

    static byte[] encodeSparse(byte[] registers) {
        ByteArrayOutputStream ops = new ByteArrayOutputStream();
        int i = 0;
        while (i < REGISTERS) {
            int value = registers[i];
            int run = 1;
            while (i + run < REGISTERS && registers[i + run] == value) {
                run++;
            }
            i += run;
            while (run > 0) {
                if (value == 0) {
                    if (run > SPARSE_ZERO_MAX_RUN) {
                        int chunk = Math.min(run, SPARSE_XZERO_MAX_RUN);
                        ops.write(0x40 | ((chunk - 1) >>> 8));
                        ops.write((chunk - 1) & 0xFF);
                        run -= chunk;
                    } else {
                        ops.write(run - 1);
                        run = 0;
                    }
                } else {
                    int chunk = Math.min(run, SPARSE_VAL_MAX_RUN);
                    ops.write(0x80 | ((value - 1) << 2) | (chunk - 1));
                    run -= chunk;
                }
            }
        }
        byte[] body = ops.toByteArray();
        byte[] bytes = header(SPARSE, HEADER_BYTES + body.length);
        System.arraycopy(body, 0, bytes, HEADER_BYTES, body.length);
        return bytes;
    }

    static byte[] decodeSparse(byte[] bytes) {
        byte[] registers = new byte[REGISTERS];
        int index = 0;
        int p = HEADER_BYTES;
        while (p < bytes.length) {
            int op = bytes[p] & 0xFF;
            if ((op & 0xC0) == 0x00) {
                index += (op & 0x3F) + 1;
                p++;
            } else if ((op & 0xC0) == 0x40) {
                if (p + 1 >= bytes.length) {
                    return null;
                }
                index += (((op & 0x3F) << 8) | (bytes[p + 1] & 0xFF)) + 1;
                p += 2;
            } else {
                int value = ((op >>> 2) & 0x1F) + 1;
                int run = (op & 0x03) + 1;
                if (index + run > REGISTERS) {
                    return null;
                }
                Arrays.fill(registers, index, index + run, (byte) value);
                index += run;
                p++;
            }
            if (index > REGISTERS) {
                return null;
            }
        }
        return index == REGISTERS ? registers : null;
    }

    static long murmurHash64A(byte[] data, long seed) {
        final long m = 0xc6a4a7935bd1e995L;
        final int r = 47;
        long h = seed ^ (data.length * m);
        int whole = data.length - (data.length & 7);
        for (int i = 0; i < whole; i += 8) {
            long k = 0;
            for (int b = 7; b >= 0; b--) {
                k = (k << 8) | (data[i + b] & 0xFFL);
            }
            k *= m;
            k ^= k >>> r;
            k *= m;
            h ^= k;
            h *= m;
        }
        int tail = data.length & 7;
        if (tail > 0) {
            for (int b = tail - 1; b >= 0; b--) {
                h ^= (data[whole + b] & 0xFFL) << (8 * b);
            }
            h *= m;
        }
        h ^= h >>> r;
        h *= m;
        h ^= h >>> r;
        return h;
    }

    static void invalidateCachedCount(byte[] bytes) {
        bytes[15] |= (byte) 0x80;
    }

    static void markCachedCountStale(byte[] previous, byte[] updated) {
        if (previous != null) {
            System.arraycopy(previous, CACHED_COUNT_OFFSET, updated, CACHED_COUNT_OFFSET, CACHED_COUNT_BYTES);
        }
        invalidateCachedCount(updated);
    }

    private static byte[] header(byte encoding, int totalBytes) {
        byte[] bytes = new byte[totalBytes];
        bytes[0] = 'H';
        bytes[1] = 'Y';
        bytes[2] = 'L';
        bytes[3] = 'L';
        bytes[4] = encoding;
        return bytes;
    }

    private static double sigma(double x) {
        if (x == 1.0) {
            return Double.POSITIVE_INFINITY;
        }
        double y = 1;
        double z = x;
        double previous;
        do {
            x *= x;
            previous = z;
            z += x * y;
            y += y;
        } while (previous != z);
        return z;
    }

    private static double tau(double x) {
        if (x == 0.0 || x == 1.0) {
            return 0.0;
        }
        double y = 1.0;
        double z = 1 - x;
        double previous;
        do {
            x = Math.sqrt(x);
            previous = z;
            y *= 0.5;
            z -= Math.pow(1 - x, 2) * y;
        } while (previous != z);
        return z / 3;
    }
}
