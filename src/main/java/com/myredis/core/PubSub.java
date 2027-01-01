package com.myredis.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PubSub {

    private final Map<String, Set<Subscriber>> channels = new HashMap<>();
    private final Map<String, Set<Subscriber>> patterns = new HashMap<>();

    boolean subscribe(Subscriber subscriber, String channel) {
        if (!subscriber.channels().add(channel)) {
            return false;
        }
        channels.computeIfAbsent(channel, c -> new LinkedHashSet<>()).add(subscriber);
        return true;
    }

    boolean unsubscribe(Subscriber subscriber, String channel) {
        if (!subscriber.channels().remove(channel)) {
            return false;
        }
        removeFrom(channels, channel, subscriber);
        return true;
    }

    boolean psubscribe(Subscriber subscriber, String pattern) {
        if (!subscriber.patterns().add(pattern)) {
            return false;
        }
        patterns.computeIfAbsent(pattern, p -> new LinkedHashSet<>()).add(subscriber);
        return true;
    }

    boolean punsubscribe(Subscriber subscriber, String pattern) {
        if (!subscriber.patterns().remove(pattern)) {
            return false;
        }
        removeFrom(patterns, pattern, subscriber);
        return true;
    }

    void forget(Subscriber subscriber) {
        for (String channel : subscriber.channelList()) {
            unsubscribe(subscriber, channel);
        }
        for (String pattern : subscriber.patternList()) {
            punsubscribe(subscriber, pattern);
        }
    }

    int publish(String channel, String message) {
        int receivers = 0;
        Set<Subscriber> direct = channels.get(channel);
        if (direct != null) {
            byte[] payload = Resp.encodeArray(List.of("message", channel, message));
            for (Subscriber subscriber : List.copyOf(direct)) {
                subscriber.deliver(payload);
                receivers++;
            }
        }
        for (Map.Entry<String, Set<Subscriber>> entry : List.copyOf(patterns.entrySet())) {
            if (Glob.matches(entry.getKey(), channel)) {
                byte[] payload = Resp.encodeArray(List.of("pmessage", entry.getKey(), channel, message));
                for (Subscriber subscriber : List.copyOf(entry.getValue())) {
                    subscriber.deliver(payload);
                    receivers++;
                }
            }
        }
        return receivers;
    }

    List<String> activeChannels(String pattern) {
        List<String> names = new ArrayList<>();
        for (String channel : channels.keySet()) {
            if (pattern == null || Glob.matches(pattern, channel)) {
                names.add(channel);
            }
        }
        return names;
    }

    int subscriberCount(String channel) {
        Set<Subscriber> subscribers = channels.get(channel);
        return subscribers == null ? 0 : subscribers.size();
    }

    int patternCount() {
        return patterns.size();
    }

    private static void removeFrom(Map<String, Set<Subscriber>> index, String name, Subscriber subscriber) {
        Set<Subscriber> subscribers = index.get(name);
        if (subscribers != null) {
            subscribers.remove(subscriber);
            if (subscribers.isEmpty()) {
                index.remove(name);
            }
        }
    }
}
