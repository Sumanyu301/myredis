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

    static RedisObject ofSet(RedisSet set, long expiresAtMillis) {
        return new RedisObject(set, expiresAtMillis, TypeEncoding.pack(TypeEncoding.TYPE_SET, set.encoding()));
    }

    static RedisObject ofSortedSet(RedisSortedSet zset, long expiresAtMillis) {
        return new RedisObject(zset, expiresAtMillis, TypeEncoding.pack(TypeEncoding.TYPE_ZSET, zset.encoding()));
    }

    static RedisObject ofHash(RedisHash hash, long expiresAtMillis) {
        return new RedisObject(hash, expiresAtMillis, TypeEncoding.pack(TypeEncoding.TYPE_HASH, hash.encoding()));
    }

    static RedisObject ofBloom(BloomFilter filter, long expiresAtMillis) {
        return new RedisObject(filter, expiresAtMillis, TypeEncoding.pack(TypeEncoding.TYPE_MODULE, TypeEncoding.ENCODING_RAW));
    }

    static RedisObject ofSds(Sds sds, long expiresAtMillis) {
        return new RedisObject(sds, expiresAtMillis, TypeEncoding.pack(TypeEncoding.TYPE_STRING, TypeEncoding.ENCODING_RAW));
    }

    RedisObject withExpiry(long newExpiresAtMillis) {
        return new RedisObject(value, newExpiresAtMillis, typeEncoding);
    }

    public String value() {
        return value instanceof Sds sds ? sds.toString() : (String) value;
    }

    Sds sds() {
        return value instanceof Sds sds ? sds : null;
    }

    public RedisList list() {
        return (RedisList) value;
    }

    public RedisSet set() {
        return (RedisSet) value;
    }

    public RedisSortedSet sortedSet() {
        return (RedisSortedSet) value;
    }

    public RedisHash hash() {
        return (RedisHash) value;
    }

    public BloomFilter bloom() {
        return (BloomFilter) value;
    }

    public long expiresAtMillis() {
        return expiresAtMillis;
    }

    public byte typeEncoding() {
        if (value instanceof RedisList list) {
            return TypeEncoding.pack(TypeEncoding.TYPE_LIST, list.encoding());
        }
        if (value instanceof RedisSet set) {
            return TypeEncoding.pack(TypeEncoding.TYPE_SET, set.encoding());
        }
        if (value instanceof RedisSortedSet zset) {
            return TypeEncoding.pack(TypeEncoding.TYPE_ZSET, zset.encoding());
        }
        if (value instanceof RedisHash hash) {
            return TypeEncoding.pack(TypeEncoding.TYPE_HASH, hash.encoding());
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

    public boolean isString() {
        return type() == TypeEncoding.TYPE_STRING;
    }

    public boolean isList() {
        return type() == TypeEncoding.TYPE_LIST;
    }

    public boolean isSet() {
        return type() == TypeEncoding.TYPE_SET;
    }

    public boolean isSortedSet() {
        return type() == TypeEncoding.TYPE_ZSET;
    }

    public boolean isHash() {
        return type() == TypeEncoding.TYPE_HASH;
    }

    public boolean isBloom() {
        return type() == TypeEncoding.TYPE_MODULE;
    }
}
