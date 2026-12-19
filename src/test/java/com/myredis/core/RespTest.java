package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RespTest {

    @Test
    void decodesSimpleString() {
        assertEquals("OK", decode("+OK\r\n"));
    }

    @Test
    void decodesError() {
        assertEquals("Error message", decode("-Error message\r\n"));
    }

    @Test
    void decodesIntegers() {
        assertEquals(0L, decode(":0\r\n"));
        assertEquals(1000L, decode(":1000\r\n"));
        assertEquals(-42L, decode(":-42\r\n"));
    }

    @Test
    void decodesBulkStrings() {
        assertEquals("hello", decode("$5\r\nhello\r\n"));
        assertEquals("", decode("$0\r\n\r\n"));
        assertNull(decode("$-1\r\n"));
    }

    @Test
    void decodesArrays() {
        assertEquals(List.of(), decode("*0\r\n"));
        assertEquals(List.of("hello", "world"), decode("*2\r\n$5\r\nhello\r\n$5\r\nworld\r\n"));
        assertEquals(List.of(1L, 2L, 3L), decode("*3\r\n:1\r\n:2\r\n:3\r\n"));
        assertEquals(List.of(1L, 2L, 3L, 4L, "hello"), decode("*5\r\n:1\r\n:2\r\n:3\r\n:4\r\n$5\r\nhello\r\n"));
    }

    @Test
    void decodesNestedArrays() {
        assertEquals(
                List.of(List.of(1L, 2L, 3L), List.of("Hello", "World")),
                decode("*2\r\n*3\r\n:1\r\n:2\r\n:3\r\n*2\r\n+Hello\r\n-World\r\n"));
    }

    @Test
    void deltaStopsAtEndOfFirstValue() {
        assertEquals(5, Resp.decodeOne(bytes("+OK\r\n:5\r\n"), 0).delta());
        assertEquals(11, Resp.decodeOne(bytes("$5\r\nhello\r\n+next\r\n"), 0).delta());
        assertEquals(12, Resp.decodeOne(bytes("*2\r\n:1\r\n:2\r\n+next\r\n"), 0).delta());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "+OK", "$5\r\nhel", "?what\r\n"})
    void rejectsEmptyIncompleteOrUnknownInput(String input) {
        assertThrows(IllegalArgumentException.class, () -> decode(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "+OK", "+OK\r", "$5\r\nhel", "*2\r\n$4\r\nPING\r\n", "*1\r\n$4"})
    void truncatedInputIsReportedAsIncomplete(String input) {
        assertThrows(Resp.IncompleteException.class, () -> decode(input));
    }

    @Test
    void unknownTypeIsNotMistakenForIncompleteInput() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> decode("?what\r\n"));
        assertFalse(e instanceof Resp.IncompleteException);
    }

    @Test
    void decodesCommandAsArrayOfStrings() {
        assertEquals(List.of("PING", "hello"), Resp.decodeArrayString(bytes("*2\r\n$4\r\nPING\r\n$5\r\nhello\r\n")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"+PING\r\n", "*2\r\n$4\r\nPING\r\n:1\r\n"})
    void rejectsCommandsThatAreNotArraysOfStrings(String input) {
        assertThrows(IllegalArgumentException.class, () -> Resp.decodeArrayString(bytes(input)));
    }

    @Test
    void encodesSimpleString() {
        assertEquals("+PONG\r\n", new String(Resp.encode("PONG", true), UTF_8));
    }

    @Test
    void encodesBulkStringWithByteLengthOfTheOriginalBytes() {
        assertEquals("$5\r\nhello\r\n", new String(Resp.encode("hello", false), UTF_8));
        byte[] utf8Request = "$6\r\nnaïve\r\n".getBytes(UTF_8);
        assertArrayEquals(utf8Request, Resp.encode((String) Resp.decode(utf8Request), false));
    }

    @Test
    void bulkStringsRoundTripArbitraryBytesUnchanged() {
        byte[] binary = {(byte) 0xFF, 0x00, (byte) 0xC3, 0x28, (byte) 0x80};
        byte[] request = new byte[4 + binary.length + 2];
        System.arraycopy("$5\r\n".getBytes(UTF_8), 0, request, 0, 4);
        System.arraycopy(binary, 0, request, 4, binary.length);
        request[request.length - 2] = '\r';
        request[request.length - 1] = '\n';

        assertArrayEquals(request, Resp.encode((String) Resp.decode(request), false));
    }

    @Test
    void encodesError() {
        assertEquals("-ERR boom\r\n", new String(Resp.encodeError("ERR boom"), UTF_8));
    }

    private static Object decode(String input) {
        return Resp.decode(bytes(input));
    }

    private static byte[] bytes(String input) {
        return input.getBytes(UTF_8);
    }
}
