package com.myredis.core;

public record RedisObject(String value, long expiresAtMillis, byte typeEncoding) {

    public static final long NO_EXPIRY = -1;

    public RedisObject(String value, long expiresAtMillis) {
        this(value, expiresAtMillis, TypeEncoding.forString(value));
    }

    public boolean hasExpiry() {
        return expiresAtMillis != NO_EXPIRY;
    }

    public boolean isExpiredAt(long nowMillis) {
        return hasExpiry() && expiresAtMillis <= nowMillis;
    }

    public int type() {
        return TypeEncoding.type(typeEncoding);
    }

    public int encoding() {
        return TypeEncoding.encoding(typeEncoding);
    }
}
