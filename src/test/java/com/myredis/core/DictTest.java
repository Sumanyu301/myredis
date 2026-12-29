package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DictTest {

    @Test
    void itStartsWithFourBucketsAndStartsRehashingWhenFull() {
        Dict<String, Integer> dict = new Dict<>();
        for (int i = 0; i < 4; i++) {
            dict.put("k" + i, i);
        }
        assertEquals(4, dict.tableSize(0));
        assertFalse(dict.isRehashing());

        dict.put("k4", 4);
        assertTrue(dict.isRehashing());
        assertEquals(8, dict.tableSize(1));
        assertEquals(0, dict.rehashIndex());
    }

    @Test
    void everyOperationMovesTheRehashForwardAndLookupsWorkMidway() {
        Dict<String, Integer> dict = new Dict<>();
        for (int i = 0; i < 64; i++) {
            dict.put("k" + i, i);
        }
        while (dict.isRehashing()) {
            dict.rehashStep();
        }
        dict.put("trigger", -1);
        assertTrue(dict.isRehashing());
        assertEquals(64, dict.tableSize(0));
        assertEquals(128, dict.tableSize(1));

        int before = dict.rehashIndex();
        assertEquals(10, dict.get("k10"));
        assertTrue(dict.rehashIndex() > before || !dict.isRehashing());

        int lookups = 0;
        while (dict.isRehashing()) {
            for (int i = 0; i < 64; i++) {
                assertEquals(i, dict.get("k" + i));
            }
            lookups++;
        }
        assertEquals(128, dict.tableSize(0));
        assertEquals(0, dict.tableSize(1));
        assertEquals(65, dict.size());
        assertTrue(lookups < 64, "rehash took " + lookups + " rounds");
    }

    @Test
    void itShrinksWhenMostlyEmpty() {
        Dict<String, Integer> dict = new Dict<>();
        for (int i = 0; i < 1000; i++) {
            dict.put("k" + i, i);
        }
        for (int i = 0; i < 995; i++) {
            dict.remove("k" + i);
        }
        while (dict.isRehashing()) {
            dict.rehashStep();
        }
        assertEquals(128, dict.tableSize(0));
        assertEquals(995, dict.get("k995"));
        assertNull(dict.get("k1"));
    }

    @Test
    void itBehavesLikeAHashMapUnderRandomOperations() {
        Random random = new Random(9);
        Dict<String, Integer> dict = new Dict<>();
        Map<String, Integer> reference = new HashMap<>();
        for (int step = 0; step < 50_000; step++) {
            String key = "k" + random.nextInt(3_000);
            switch (random.nextInt(3)) {
                case 0 -> assertEquals(reference.put(key, step), dict.put(key, step));
                case 1 -> assertEquals(reference.remove(key), dict.remove(key));
                default -> assertEquals(reference.get(key), dict.get(key));
            }
            assertEquals(reference.size(), dict.size());
        }
        Map<String, Integer> copy = new HashMap<>();
        dict.entries().forEach(e -> copy.put(e.getKey(), e.getValue()));
        assertEquals(reference, copy);
    }
}
