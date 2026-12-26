package com.myredis.core;

public final class RedisObject {

    public static final long NO_EXPIRY = -1;

    private final Object value;
    private final long expiresAtMillis;
    private final byte typeEncoding;
    private int lastAccessedStamp;

    public RedisObject(String value, long expiresAtMillis, byte typeEncoding) {
        this((Object) value, expiresAtMillis, typeEncoding);
    }

    private RedisObject(Object value, long expiresAtMillis, byte typeEncoding) {
        this.value = value;
        this.expiresAtMillis = expiresAtMillis;
        this.typeEncoding = typeEncoding;
    }

    public RedisObject(String value, long expiresAtMillis) {
        this(value, expiresAtMillis, TypeEncoding.forString(value));
    }

    static RedisObject ofList(RedisList list, long expiresAtMillis) {
        return new RedisObject(list, expiresAtMillis, TypeEncoding.pack(TypeEncoding.TYPE_LIST, list.encoding()));
    }

    RedisObject withExpiry(long newExpiresAtMillis) {
        return new RedisObject(value, newExpiresAtMillis, typeEncoding);
    }

    public String value() {
        return (String) value;
    }

    public RedisList list() {
        return (RedisList) value;
    }

    public long expiresAtMillis() {
        return expiresAtMillis;
    }

    public byte typeEncoding() {
        if (value instanceof RedisList list) {
            return TypeEncoding.pack(TypeEncoding.TYPE_LIST, list.encoding());
        }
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
        return TypeEncoding.type(typeEncoding());
    }

    public int encoding() {
        return TypeEncoding.encoding(typeEncoding());
    }

    public boolean isList() {
        return type() == TypeEncoding.TYPE_LIST;
    }
}
