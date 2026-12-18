package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreTest {

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE);

    @Test
    void readingAnExpiredKeyRemovesItFromMemory() {
        store.put("k", expiringIn(1_000));
        assertEquals(1, store.size());

        clock.advanceMillis(1_000);

        assertNull(store.get("k"));
        assertEquals(0, store.size());
    }

    @Test
    void deleteReportsWhetherALiveKeyWasRemoved() {
        store.put("k", persistent());
        assertTrue(store.delete("k"));
        assertFalse(store.delete("k"));
    }

    @Test
    void deletingAnExpiredKeyDoesNotCountAsDeleted() {
        store.put("k", expiringIn(1_000));
        clock.advanceMillis(1_000);
        assertFalse(store.delete("k"));
        assertEquals(0, store.size());
    }

    @Test
    void activeExpiryRemovesExpiredKeysWithoutAnyReads() {
        for (int i = 0; i < 500; i++) {
            store.put("dead" + i, expiringIn(1_000));
        }
        clock.advanceMillis(1_000);

        assertEquals(500, store.deleteExpiredKeys());
        assertEquals(0, store.size());
    }

    @Test
    void activeExpiryNeverTouchesLiveKeys() {
        for (int i = 0; i < 100; i++) {
            store.put("dead" + i, expiringIn(1_000));
            store.put("later" + i, expiringIn(60_000));
            store.put("forever" + i, persistent());
        }
        clock.advanceMillis(1_000);

        int deleted = store.deleteExpiredKeys();

        assertTrue(deleted > 0);
        assertEquals(300 - deleted, store.size());
        for (int i = 0; i < 100; i++) {
            assertNotNull(store.get("later" + i));
            assertNotNull(store.get("forever" + i));
        }
    }

    @Test
    void stragglersLeftByActiveExpiryAreStillHiddenAndRemovedOnRead() {
        for (int i = 0; i < 100; i++) {
            store.put("dead" + i, expiringIn(1_000));
            store.put("later" + i, expiringIn(60_000));
        }
        clock.advanceMillis(1_000);
        store.deleteExpiredKeys();
        assertTrue(store.size() > 100);

        for (int i = 0; i < 100; i++) {
            assertNull(store.get("dead" + i));
        }
        assertEquals(100, store.size());
    }

    @Test
    void activeExpiryStopsEarlyWhenMostSampledKeysAreAlive() {
        for (int i = 0; i < 1_000; i++) {
            store.put("later" + i, expiringIn(60_000));
        }
        store.put("dead", expiringIn(1_000));
        clock.advanceMillis(1_000);

        int deleted = store.deleteExpiredKeys();

        assertTrue(deleted <= 1);
        assertTrue(store.size() >= 1_000);
    }

    @Test
    void overwritingWithoutExpiryTakesKeyOutOfActiveExpiry() {
        store.put("k", expiringIn(1_000));
        store.put("k", persistent());
        clock.advanceMillis(1_000);

        assertEquals(0, store.deleteExpiredKeys());
        assertNotNull(store.get("k"));
    }

    @Test
    void addingAKeyPastTheLimitEvictsOneExistingKey() {
        Store limited = new Store(clock, new Random(42), 3);
        limited.put("a", persistent());
        limited.put("b", persistent());
        limited.put("c", persistent());

        limited.put("d", persistent());

        assertEquals(3, limited.size());
        assertNotNull(limited.get("d"));
    }

    @Test
    void overwritingAnExistingKeyAtTheLimitEvictsNothing() {
        Store limited = new Store(clock, new Random(42), 2);
        limited.put("a", persistent());
        limited.put("b", persistent());

        limited.put("a", persistent());

        assertNotNull(limited.get("a"));
        assertNotNull(limited.get("b"));
    }

    @Test
    void evictedKeyWithExpiryLeavesActiveExpiryToo() {
        Store limited = new Store(clock, new Random(42), 1);
        limited.put("old", expiringIn(1_000));
        limited.put("new", persistent());
        clock.advanceMillis(1_000);

        assertEquals(0, limited.deleteExpiredKeys());
        assertEquals(1, limited.size());
    }

    private RedisObject expiringIn(long millis) {
        return new RedisObject("v", clock.millis() + millis);
    }

    private static RedisObject persistent() {
        return new RedisObject("v", RedisObject.NO_EXPIRY);
    }
}
