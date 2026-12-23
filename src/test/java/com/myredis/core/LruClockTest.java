package com.myredis.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LruClockTest {

    @Test
    void stampIsTheTimeInSecondsKeptTo24Bits() {
        assertEquals(42, LruClock.stamp(42_999));
        assertEquals(0, LruClock.stamp((1L << 24) * 1000));
        assertEquals(7, LruClock.stamp(((1L << 24) + 7) * 1000));
    }

    @Test
    void idleTimeIsHowManySecondsSinceTheStamp() {
        assertEquals(0, LruClock.idleSeconds(100, 100));
        assertEquals(30, LruClock.idleSeconds(130, 100));
    }

    @Test
    void idleTimeSurvivesTheClockWrappingAround() {
        int justBeforeWrap = LruClock.MAX - 4;
        int justAfterWrap = 5;
        assertEquals(10, LruClock.idleSeconds(justAfterWrap, justBeforeWrap));
    }
}
