package com.myredis.config;

public final class Config {

    public static final String HOST = "0.0.0.0";
    public static final int PORT = 7379;
    public static final int KEYS_LIMIT = 5;
    public static final String AOF_FILE = "myredis.aof";

    private Config() {}
}
