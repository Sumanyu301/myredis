package com.myredis.core;

public enum EvictionPolicy {
    SIMPLE_FIRST,
    ALLKEYS_RANDOM,
    ALLKEYS_LRU,
    ALLKEYS_LFU;

    public String configName() {
        return name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    public static EvictionPolicy fromConfigName(String name) {
        for (EvictionPolicy policy : values()) {
            if (policy != SIMPLE_FIRST && policy.configName().equalsIgnoreCase(name)) {
                return policy;
            }
        }
        return null;
    }
}
