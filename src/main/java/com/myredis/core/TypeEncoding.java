package com.myredis.core;

public final class TypeEncoding {

    public static final int TYPE_STRING = 0 << 4;
    public static final int TYPE_LIST = 1 << 4;
    public static final int TYPE_SET = 2 << 4;
    public static final int TYPE_ZSET = 3 << 4;
    public static final int TYPE_HASH = 4 << 4;
    public static final int TYPE_MODULE = 5 << 4;

    public static final int ENCODING_RAW = 0;
    public static final int ENCODING_INT = 1;
    public static final int ENCODING_HT = 2;
    public static final int ENCODING_INTSET = 6;
    public static final int ENCODING_SKIPLIST = 7;
    public static final int ENCODING_EMBSTR = 8;
    public static final int ENCODING_QUICKLIST = 9;
    public static final int ENCODING_LISTPACK = 11;

    static final int EMBSTR_MAX_BYTES = 44;

    private static final int LOW_FOUR_BITS = 0b0000_1111;

    private TypeEncoding() {
    }

    public static byte pack(int type, int encoding) {
        return (byte) (type | encoding);
    }

    public static int type(byte typeEncoding) {
        return typeEncoding & ~LOW_FOUR_BITS & 0xFF;
    }

    public static int encoding(byte typeEncoding) {
        return typeEncoding & LOW_FOUR_BITS;
    }

    public static byte forString(String value) {
        if (isCanonicalLong(value)) {
            return pack(TYPE_STRING, ENCODING_INT);
        }
        if (value.length() <= EMBSTR_MAX_BYTES) {
            return pack(TYPE_STRING, ENCODING_EMBSTR);
        }
        return pack(TYPE_STRING, ENCODING_RAW);
    }

    public static String encodingName(byte typeEncoding) {
        return switch (encoding(typeEncoding)) {
            case ENCODING_INT -> "int";
            case ENCODING_HT -> "hashtable";
            case ENCODING_INTSET -> "intset";
            case ENCODING_SKIPLIST -> "skiplist";
            case ENCODING_EMBSTR -> "embstr";
            case ENCODING_QUICKLIST -> "quicklist";
            case ENCODING_LISTPACK -> "listpack";
            default -> "raw";
        };
    }

    static boolean isCanonicalLong(String value) {
        if (value.isEmpty() || value.length() > 20) {
            return false;
        }
        try {
            return Long.toString(Long.parseLong(value)).equals(value);
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
