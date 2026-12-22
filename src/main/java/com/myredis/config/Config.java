package com.myredis.config;

import com.myredis.core.EvictionPolicy;

public final class Config {

    public static final String HOST = "0.0.0.0";
    public static final int PORT = 7379;
    public static final int KEYS_LIMIT = 100;
    public static final EvictionPolicy EVICTION_POLICY = EvictionPolicy.ALLKEYS_RANDOM;
    public static final double EVICTION_RATIO = 0.40;
    public static final String AOF_FILE = "myredis.aof";

    private Config() {}
}
