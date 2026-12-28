package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntsetTest {

    @Test
    void smallNumbersAreStoredSortedInTwoBytesEachLikeRedis() {
        Intset intset = new Intset();
        intset.add(5);
        intset.add(-1);
        intset.add(300);

        assertArrayEquals(new byte[]{
                2, 0, 0, 0, 3, 0, 0, 0,
                (byte) 0xFF, (byte) 0xFF, 5, 0, 0x2C, 0x01
        }, intset.bytes());
    }

    @Test
    void aBigNumberUpgradesEveryEntryToTheWiderWidth() {
        Intset intset = new Intset();
        intset.add(1);
        intset.add(2);
        assertEquals(2, intset.width());

        intset.add(100_000);
        assertEquals(4, intset.width());
        assertEquals(Intset.HEADER_BYTES + 3 * 4, intset.totalBytes());

        intset.add(-5_000_000_000L);
        assertEquals(8, intset.width());
        assertEquals(List.of(-5_000_000_000L, 1L, 2L, 100_000L), intset.values());
    }

    @Test
    void duplicatesAreIgnoredAndRemoveKeepsOrder() {
        Intset intset = new Intset();
        for (long v : new long[]{9, 3, 7, 3, 1}) {
            intset.add(v);
        }
        assertEquals(List.of(1L, 3L, 7L, 9L), intset.values());

        assertTrue(intset.remove(3));
        assertFalse(intset.remove(3));
        assertFalse(intset.remove(1_000_000));
        assertEquals(List.of(1L, 7L, 9L), intset.values());
        assertTrue(intset.contains(7));
        assertFalse(intset.contains(1_000_000));
    }
}
