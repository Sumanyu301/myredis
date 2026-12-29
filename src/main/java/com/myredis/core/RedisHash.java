package com.myredis.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class RedisHash {

    public static final int DEFAULT_MAX_LISTPACK_ENTRIES = 128;
    public static final int DEFAULT_MAX_LISTPACK_VALUE = 64;

    private final int maxListpackEntries;
    private final int maxListpackValue;
    private Listpack listpack = new Listpack();
    private Dict<String, String> dict;

    RedisHash() {
        this(DEFAULT_MAX_LISTPACK_ENTRIES, DEFAULT_MAX_LISTPACK_VALUE);
    }

    RedisHash(int maxListpackEntries, int maxListpackValue) {
        this.maxListpackEntries = maxListpackEntries;
        this.maxListpackValue = maxListpackValue;
    }

    public int encoding() {
        return listpack != null ? TypeEncoding.ENCODING_LISTPACK : TypeEncoding.ENCODING_HT;
    }

    public int size() {
        return listpack != null ? listpack.size() / 2 : dict.size();
    }

    public String get(String field) {
        if (dict != null) {
            return dict.get(field);
        }
        List<String> flat = listpack.values();
        for (int i = 0; i < flat.size(); i += 2) {
            if (flat.get(i).equals(field)) {
                return flat.get(i + 1);
            }
        }
        return null;
    }

    public boolean put(String field, String value) {
        if (listpack != null && (field.length() > maxListpackValue || value.length() > maxListpackValue)) {
            convertToDict();
        }
        if (dict != null) {
            return dict.put(field, value) == null;
        }
        List<String> flat = listpack.values();
        for (int i = 0; i < flat.size(); i += 2) {
            if (flat.get(i).equals(field)) {
                flat.set(i + 1, value);
                rebuildListpack(flat);
                return false;
            }
        }
        if (size() + 1 > maxListpackEntries) {
            convertToDict();
            return dict.put(field, value) == null;
        }
        listpack.pushTail(field);
        listpack.pushTail(value);
        return true;
    }

    public boolean remove(String field) {
        if (dict != null) {
            return dict.remove(field) != null;
        }
        List<String> flat = listpack.values();
        for (int i = 0; i < flat.size(); i += 2) {
            if (flat.get(i).equals(field)) {
                flat.remove(i + 1);
                flat.remove(i);
                rebuildListpack(flat);
                return true;
            }
        }
        return false;
    }

    public List<Map.Entry<String, String>> entries() {
        if (dict != null) {
            return dict.entries();
        }
        List<String> flat = listpack.values();
        List<Map.Entry<String, String>> entries = new ArrayList<>(flat.size() / 2);
        for (int i = 0; i < flat.size(); i += 2) {
            entries.add(Map.entry(flat.get(i), flat.get(i + 1)));
        }
        return entries;
    }

    Dict<String, String> dict() {
        return dict;
    }

    private void rebuildListpack(List<String> flat) {
        Listpack rebuilt = new Listpack();
        flat.forEach(rebuilt::pushTail);
        listpack = rebuilt;
    }

    private void convertToDict() {
        List<Map.Entry<String, String>> existing = entries();
        dict = new Dict<>();
        for (Map.Entry<String, String> entry : existing) {
            dict.put(entry.getKey(), entry.getValue());
        }
        listpack = null;
    }
}
