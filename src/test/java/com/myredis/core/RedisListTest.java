package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisListTest {

    @Test
    void aQuicklistSplitsIntoNodesThatEachStayUnderTheLimit() {
        RedisList list = new RedisList(64);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            list.pushTail("v" + i);
            expected.add("v" + i);
        }

        assertEquals(TypeEncoding.ENCODING_QUICKLIST, list.encoding());
        assertTrue(list.nodeCount() > 1);
        assertEquals(expected, list.values());
    }

    @Test
    void pushingToTheHeadOfAQuicklistKeepsOrder() {
        RedisList list = new RedisList(32);
        for (int i = 0; i < 30; i++) {
            list.pushHead(Integer.toString(i));
        }

        assertEquals("29", list.values().get(0));
        assertEquals("0", list.values().get(29));
        assertEquals("29", list.popHead());
        assertEquals("0", list.popTail());
        assertEquals(28, list.size());
    }

    @Test
    void aRangeAcrossManyNodesMatchesTheFullList() {
        RedisList list = new RedisList(64);
        for (int i = 0; i < 1_000; i++) {
            list.pushTail("v" + i);
        }
        List<String> all = list.values();
        for (long[] range : new long[][] {{0, 99}, {5, 5}, {37, 412}, {-100, -1}, {990, 5000}, {-5000, 3}}) {
            int size = all.size();
            int from = (int) (range[0] < 0 ? Math.max(0, size + range[0]) : range[0]);
            int to = (int) (range[1] < 0 ? size + range[1] : Math.min(range[1], size - 1));
            assertEquals(all.subList(from, to + 1), list.range(range[0], range[1]));
        }
    }
}
