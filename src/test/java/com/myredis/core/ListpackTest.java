package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ListpackTest {

    @Test
    void anEmptyListpackIsSevenBytes() {
        Listpack listpack = new Listpack();

        assertArrayEquals(bytes(7, 0, 0, 0, 0, 0, 0xFF), listpack.bytes());
    }

    @Test
    void aSmallNumberAndAShortStringAreStoredByteForByteLikeRedis() {
        Listpack listpack = new Listpack();
        listpack.pushTail("5");
        listpack.pushTail("hi");

        assertArrayEquals(bytes(
                13, 0, 0, 0, 2, 0,
                0x05, 1,
                0x82, 'h', 'i', 3,
                0xFF), listpack.bytes());
    }

    @Test
    void everyValueComesBackExactlyAsItWent() {
        List<String> values = List.of(
                "0", "127", "128", "-1", "4095", "-4096", "4096", "32767", "-32768",
                "8388607", "-8388608", "2147483647", "-2147483648", "9223372036854775807",
                "007", "+5", "", "hello", "x".repeat(63), "y".repeat(64), "z".repeat(4095), "w".repeat(4096));
        Listpack listpack = new Listpack();
        values.forEach(listpack::pushTail);

        assertEquals(values, listpack.values());
        assertEquals(values.reversed(), listpack.valuesBackwards());
        assertEquals(values.size(), listpack.size());
        assertEquals(listpack.bytes().length, listpack.totalBytes());
    }

    @Test
    void numbersTakeFewerBytesThanTheirDigits() {
        assertEquals(2, Listpack.entryBytes("100"));
        assertEquals(3, Listpack.entryBytes("4000"));
        assertEquals(4, Listpack.entryBytes("30000"));
        assertEquals(10, Listpack.entryBytes("9223372036854775807"));
    }

    @Test
    void pushAndPopWorkOnBothEnds() {
        Listpack listpack = new Listpack();
        listpack.pushTail("b");
        listpack.pushHead("a");
        listpack.pushTail("c");

        assertEquals("a", listpack.popHead());
        assertEquals("c", listpack.popTail());
        assertEquals("b", listpack.popTail());
        assertNull(listpack.popHead());
        assertArrayEquals(new Listpack().bytes(), listpack.bytes());
    }

    @Test
    void backlenIsReadFromRightToLeft() {
        for (int length : new int[] {0, 127, 128, 16382, 16383, 2097150, 2097151}) {
            byte[] encoded = Listpack.encodeBacklen(length);
            assertEquals(length, Listpack.decodeBacklen(encoded, encoded.length - 1));
        }
    }

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }
}
