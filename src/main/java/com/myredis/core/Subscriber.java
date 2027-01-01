package com.myredis.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

public final class Subscriber {

    private final Consumer<byte[]> outbox;
    private final Set<String> channels = new LinkedHashSet<>();
    private final Set<String> patterns = new LinkedHashSet<>();

    public Subscriber(Consumer<byte[]> outbox) {
        this.outbox = outbox;
    }

    public static Subscriber discarding() {
        return new Subscriber(message -> {
        });
    }

    void deliver(byte[] message) {
        outbox.accept(message);
    }

    public boolean isSubscribed() {
        return !channels.isEmpty() || !patterns.isEmpty();
    }

    int subscriptionCount() {
        return channels.size() + patterns.size();
    }

    Set<String> channels() {
        return channels;
    }

    Set<String> patterns() {
        return patterns;
    }

    List<String> channelList() {
        return List.copyOf(channels);
    }

    List<String> patternList() {
        return List.copyOf(patterns);
    }
}
