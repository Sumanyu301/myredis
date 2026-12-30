package com.myredis.core;

import java.util.random.RandomGenerator;

final class Lfu {

    static final int INIT_VAL = 5;
    static final int MAX_COUNTER = 255;
    static final int LOG_FACTOR = 10;
    static final int DECAY_MINUTES = 1;
    static final int MINUTES_MASK = 0xFFFF;

    private Lfu() {
    }

    static int minutes(long epochMillis) {
        return (int) ((epochMillis / 60_000) & MINUTES_MASK);
    }

    static int initial(long epochMillis) {
        return (minutes(epochMillis) << 8) | INIT_VAL;
    }

    static int counter(int stamp, long epochMillis) {
        int lastDecrement = stamp >>> 8;
        int counter = stamp & 0xFF;
        int periods = elapsedMinutes(lastDecrement, minutes(epochMillis)) / DECAY_MINUTES;
        return periods >= counter ? 0 : counter - periods;
    }

    static int touched(int stamp, long epochMillis, RandomGenerator random) {
        int counter = logIncrement(counter(stamp, epochMillis), random);
        return (minutes(epochMillis) << 8) | counter;
    }

    static int logIncrement(int counter, RandomGenerator random) {
        if (counter == MAX_COUNTER) {
            return MAX_COUNTER;
        }
        double base = Math.max(0, counter - INIT_VAL);
        double probability = 1.0 / (base * LOG_FACTOR + 1);
        return random.nextDouble() < probability ? counter + 1 : counter;
    }

    private static int elapsedMinutes(int then, int now) {
        return now >= then ? now - then : MINUTES_MASK - then + now;
    }
}
