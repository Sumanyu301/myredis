package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

public final class Resp {

    public record Decoded(Object value, int delta) {}

    public static final class IncompleteException extends IllegalArgumentException {
        IncompleteException(String message) {
            super(message);
        }
    }

    private Resp() {}

    public static Object decode(byte[] data) {
        return decodeOne(data, 0).value();
    }

    public static List<String> decodeArrayString(byte[] data) {
        return toArrayString(decode(data));
    }

    public static List<String> toArrayString(Object value) {
        if (!(value instanceof List<?> items)) {
            throw new IllegalArgumentException("expected an array");
        }
        List<String> tokens = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof String token)) {
                throw new IllegalArgumentException("expected an array of strings");
            }
            tokens.add(token);
        }
        return tokens;
    }

    public static byte[] encode(String value, boolean isSimple) {
        String encoded = isSimple
                ? "+" + value + "\r\n"
                : "$" + value.getBytes(ISO_8859_1).length + "\r\n" + value + "\r\n";
        return encoded.getBytes(ISO_8859_1);
    }

    public static byte[] encodeArray(List<String> values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("*" + values.size() + "\r\n").getBytes(ISO_8859_1));
        for (String value : values) {
            out.writeBytes(encode(value, false));
        }
        return out.toByteArray();
    }

    public static byte[] encodeArrayOfReplies(List<byte[]> replies) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("*" + replies.size() + "\r\n").getBytes(ISO_8859_1));
        replies.forEach(out::writeBytes);
        return out.toByteArray();
    }

    public static byte[] encodeError(String message) {
        return ("-" + message + "\r\n").getBytes(ISO_8859_1);
    }

    public static byte[] encodeInteger(long value) {
        return (":" + value + "\r\n").getBytes(ISO_8859_1);
    }

    public static byte[] encodeNilArray() {
        return "*-1\r\n".getBytes(ISO_8859_1);
    }

    public static byte[] encodeNil() {
        return "$-1\r\n".getBytes(ISO_8859_1);
    }

    public static Decoded decodeOne(byte[] data, int start) {
        if (start >= data.length) {
            throw new IncompleteException("no data");
        }
        return switch (data[start]) {
            case '+' -> readSimpleString(data, start);
            case '-' -> readError(data, start);
            case ':' -> readInteger(data, start);
            case '$' -> readBulkString(data, start);
            case '*' -> readArray(data, start);
            default -> throw new IllegalArgumentException("unknown RESP type: " + (char) data[start]);
        };
    }

    private static Decoded readSimpleString(byte[] data, int start) {
        int pos = start + 1;
        while (pos < data.length && data[pos] != '\r') {
            pos++;
        }
        if (pos + 1 >= data.length) {
            throw new IncompleteException("incomplete line");
        }
        String value = new String(data, start + 1, pos - start - 1, ISO_8859_1);
        return new Decoded(value, pos + 2 - start);
    }

    private static Decoded readError(byte[] data, int start) {
        return readSimpleString(data, start);
    }

    private static Decoded readInteger(byte[] data, int start) {
        Decoded line = readSimpleString(data, start);
        return new Decoded(Long.parseLong((String) line.value()), line.delta());
    }

    private static Decoded readBulkString(byte[] data, int start) {
        Decoded header = readInteger(data, start);
        int length = Math.toIntExact((Long) header.value());
        if (length < 0) {
            return new Decoded(null, header.delta());
        }
        int pos = start + header.delta();
        if (pos + length + 2 > data.length) {
            throw new IncompleteException("incomplete bulk string");
        }
        String value = new String(data, pos, length, ISO_8859_1);
        return new Decoded(value, pos + length + 2 - start);
    }

    private static Decoded readArray(byte[] data, int start) {
        Decoded header = readInteger(data, start);
        int count = Math.toIntExact((Long) header.value());
        if (count < 0) {
            return new Decoded(null, header.delta());
        }
        int pos = start + header.delta();
        List<Object> elements = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Decoded element = decodeOne(data, pos);
            elements.add(element.value());
            pos += element.delta();
        }
        return new Decoded(elements, pos - start);
    }
}
