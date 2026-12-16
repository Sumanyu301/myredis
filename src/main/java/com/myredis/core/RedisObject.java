package com.myredis.core;

public record RedisObject(String value, long expiresAtMillis) {

    public static final long NO_EXPIRY = -1;

    public boolean hasExpiry() {
        return expiresAtMillis != NO_EXPIRY;
    }

    public boolean isExpiredAt(long nowMillis) {
        return hasExpiry() && expiresAtMillis <= nowMillis;
    }
}
