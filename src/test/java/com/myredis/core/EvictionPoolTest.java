package com.myredis.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EvictionPoolTest {

    private static final int NOW = 1_000;

    @Test
    void popsTheIdlestKeyFirst() {
        EvictionPool pool = new EvictionPool(16);
        pool.offer("recent", NOW - 1, NOW);
        pool.offer("oldest", NOW - 500, NOW);
        pool.offer("middle", NOW - 50, NOW);

        assertEquals("oldest", pool.popIdlest());
        assertEquals("middle", pool.popIdlest());
        assertEquals("recent", pool.popIdlest());
        assertNull(pool.popIdlest());
    }

    @Test
    void whenFullItKeepsOnlyTheIdlestCandidates() {
        EvictionPool pool = new EvictionPool(2);
        pool.offer("a", NOW - 10, NOW);
        pool.offer("b", NOW - 20, NOW);
        pool.offer("fresh", NOW, NOW);
        pool.offer("ancient", NOW - 900, NOW);

        assertEquals(2, pool.size());
        assertEquals("ancient", pool.popIdlest());
        assertEquals("b", pool.popIdlest());
    }

    @Test
    void theSameKeyIsNeverInThePoolTwice() {
        EvictionPool pool = new EvictionPool(16);
        pool.offer("k", NOW - 10, NOW);
        pool.offer("k", NOW - 10, NOW);

        assertEquals(1, pool.size());
    }

    @Test
    void aForgottenKeyLeavesThePool() {
        EvictionPool pool = new EvictionPool(16);
        pool.offer("gone", NOW - 99, NOW);
        pool.offer("kept", NOW - 1, NOW);

        pool.forget("gone");

        assertEquals("kept", pool.popIdlest());
        assertNull(pool.popIdlest());
    }
}
