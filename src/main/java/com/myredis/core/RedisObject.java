package com.myredis.core;

public final class RedisObject {

    public static final long NO_EXPIRY = -1;

    private final String value;
    private final long expiresAtMillis;
    private final byte typeEncoding;
    private int lastAccessedStamp;

    public RedisObject(String value, long expiresAtMillis, byte typeEncoding) {
        this.value = value;
        this.expiresAtMillis = expiresAtMillis;
        this.typeEncoding = typeEncoding;
    }

    public RedisObject(String value, long expiresAtMillis) {
        this(value, expiresAtMillis, TypeEncoding.forString(value));
    }

    public String value() {
        return value;
    }

    public long expiresAtMillis() {
        return expiresAtMillis;
    }

    public byte typeEncoding() {
        return typeEncoding;
    }

    public int lastAccessedStamp() {
        return lastAccessedStamp;
    }

    void touch(int stamp) {
        lastAccessedStamp = stamp;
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
