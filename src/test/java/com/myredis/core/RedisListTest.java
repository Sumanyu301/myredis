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
}
