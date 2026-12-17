package com.myredis.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreTest {

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock);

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

    private RedisObject expiringIn(long millis) {
        return new RedisObject("v", clock.millis() + millis);
    }

    private static RedisObject persistent() {
        return new RedisObject("v", RedisObject.NO_EXPIRY);
    }
}
