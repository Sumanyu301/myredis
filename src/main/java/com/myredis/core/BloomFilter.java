package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

public final class BloomFilter {

    public static final double DEFAULT_ERROR_RATE = 0.01;
    public static final long DEFAULT_CAPACITY = 100;
    public static final int DEFAULT_EXPANSION = 2;
    static final double ERROR_TIGHTENING_RATIO = 0.5;
    static final long FIRST_HASH_SEED = 0xc6a4a7935bd1e995L;
    private static final double LN2 = Math.log(2);

    static final class Layer {
        private final long[] words;
        private final long bits;
        private final int hashes;
        private final long capacity;
        private final double errorRate;
        private long items;

        Layer(long capacity, double errorRate) {
            this.capacity = capacity;
            this.errorRate = errorRate;
            double bitsPerItem = -Math.log(errorRate) / (LN2 * LN2);
            this.bits = Math.max(64, (long) Math.ceil(capacity * bitsPerItem));
            this.hashes = (int) Math.ceil(LN2 * bitsPerItem);
            this.words = new long[(int) ((bits + 63) / 64)];
        }

        private Layer(long capacity, double errorRate, long bits, int hashes, long items, long[] words) {
            this.capacity = capacity;
            this.errorRate = errorRate;
            this.bits = bits;
            this.hashes = hashes;
            this.items = items;
            this.words = words;
        }

        boolean contains(long a, long b) {
            for (int i = 0; i < hashes; i++) {
                long bit = Long.remainderUnsigned(a + i * b, bits);
                if ((words[(int) (bit >>> 6)] & (1L << (bit & 63))) == 0) {
                    return false;
                }
            }
            return true;
        }

        void add(long a, long b) {
            for (int i = 0; i < hashes; i++) {
                long bit = Long.remainderUnsigned(a + i * b, bits);
                words[(int) (bit >>> 6)] |= 1L << (bit & 63);
            }
            items++;
        }

        boolean isFull() {
            return items >= capacity;
        }

        long bits() {
            return bits;
        }

        int hashes() {
            return hashes;
        }
    }

    private final List<Layer> layers = new ArrayList<>();
    private final int expansion;
    private final boolean nonScaling;

    public BloomFilter(double errorRate, long capacity, int expansion, boolean nonScaling) {
        this.expansion = expansion;
        this.nonScaling = nonScaling;
        layers.add(new Layer(capacity, errorRate));
    }

    private BloomFilter(int expansion, boolean nonScaling) {
        this.expansion = expansion;
        this.nonScaling = nonScaling;
    }

    public static BloomFilter withDefaults() {
        return new BloomFilter(DEFAULT_ERROR_RATE, DEFAULT_CAPACITY, DEFAULT_EXPANSION, false);
    }

    public boolean contains(String item) {
        byte[] bytes = item.getBytes(ISO_8859_1);
        long a = HyperLogLog.murmurHash64A(bytes, FIRST_HASH_SEED);
        long b = HyperLogLog.murmurHash64A(bytes, a);
        for (Layer layer : layers) {
            if (layer.contains(a, b)) {
                return true;
            }
        }
        return false;
    }

    public boolean add(String item) {
        if (contains(item)) {
            return false;
        }
        Layer last = layers.get(layers.size() - 1);
        if (last.isFull()) {
            if (nonScaling) {
                throw new IllegalStateException("non scaling filter is full");
            }
            last = new Layer(last.capacity * expansion, last.errorRate * ERROR_TIGHTENING_RATIO);
            layers.add(last);
        }
        byte[] bytes = item.getBytes(ISO_8859_1);
        long a = HyperLogLog.murmurHash64A(bytes, FIRST_HASH_SEED);
        last.add(a, HyperLogLog.murmurHash64A(bytes, a));
        return true;
    }

    public long items() {
        long total = 0;
        for (Layer layer : layers) {
            total += layer.items;
        }
        return total;
    }

    public long capacity() {
        long total = 0;
        for (Layer layer : layers) {
            total += layer.capacity;
        }
        return total;
    }

    public long sizeInBytes() {
        long total = 0;
        for (Layer layer : layers) {
            total += layer.words.length * 8L;
        }
        return total;
    }

    public int layerCount() {
        return layers.size();
    }

    List<Layer> layers() {
        return List.copyOf(layers);
    }

    public int expansion() {
        return expansion;
    }

    public boolean isNonScaling() {
        return nonScaling;
    }

    public String dump() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer header = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(expansion).put((byte) (nonScaling ? 1 : 0)).putInt(layers.size());
        out.writeBytes(header.array());
        for (Layer layer : layers) {
            ByteBuffer meta = ByteBuffer.allocate(36 + layer.words.length * 8).order(ByteOrder.LITTLE_ENDIAN);
            meta.putLong(layer.capacity).putDouble(layer.errorRate).putLong(layer.bits).putInt(layer.hashes).putLong(layer.items);
            for (long word : layer.words) {
                meta.putLong(word);
            }
            out.writeBytes(meta.array());
        }
        return out.toString(ISO_8859_1);
    }

    public static BloomFilter load(String dump) {
        ByteBuffer in = ByteBuffer.wrap(dump.getBytes(ISO_8859_1)).order(ByteOrder.LITTLE_ENDIAN);
        BloomFilter filter = new BloomFilter(in.getInt(), in.get() == 1);
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            long capacity = in.getLong();
            double errorRate = in.getDouble();
            long bits = in.getLong();
            int hashes = in.getInt();
            long items = in.getLong();
            long[] words = new long[(int) ((bits + 63) / 64)];
            for (int w = 0; w < words.length; w++) {
                words[w] = in.getLong();
            }
            filter.layers.add(new Layer(capacity, errorRate, bits, hashes, items, words));
        }
        if (in.hasRemaining() || filter.layers.isEmpty()) {
            throw new IllegalArgumentException("invalid bloom filter dump");
        }
        return filter;
    }
}
