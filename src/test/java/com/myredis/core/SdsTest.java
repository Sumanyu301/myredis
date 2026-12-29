package com.myredis.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SdsTest {

    @Test
    void aFreshSdsHasNoSpareRoom() {
        Sds sds = new Sds("hello");
        assertEquals(5, sds.length());
        assertEquals(0, sds.available());
    }

    @Test
    void growingDoublesTheNeededSizeSoTheNextAppendsAreFree() {
        Sds sds = new Sds("hello");
        sds.append(" world");
        assertEquals(11, sds.length());
        assertEquals(22, sds.alloc());

        int allocBefore = sds.alloc();
        sds.append("!!!!!");
        assertEquals(allocBefore, sds.alloc());
        assertEquals("hello world!!!!!", sds.toString());
    }

    @Test
    void pastOneMegabyteItGrowsByOneMegabyteAtATime() {
        Sds sds = new Sds("x".repeat(Sds.MAX_PREALLOC));
        sds.append("y");
        assertEquals(Sds.MAX_PREALLOC + 1, sds.length());
        assertEquals(2 * Sds.MAX_PREALLOC + 1, sds.alloc());
    }

    @Test
    void theHeaderGetsBiggerAsTheStringDoes() {
        assertEquals("sdshdr8", new Sds("x".repeat(255)).headerType());
        assertEquals("sdshdr16", new Sds("x".repeat(256)).headerType());
        assertEquals("sdshdr32", new Sds("x".repeat(70_000)).headerType());
        assertEquals(3, new Sds("a").headerBytes());
    }

    @Test
    void manySmallAppendsCopyOnlyAHandfulOfTimes() {
        Sds sds = new Sds("");
        int reallocations = 0;
        int lastAlloc = sds.alloc();
        for (int i = 0; i < 100_000; i++) {
            sds.append("a");
            if (sds.alloc() != lastAlloc) {
                reallocations++;
                lastAlloc = sds.alloc();
            }
        }
        assertEquals(16, reallocations);
    }
}
