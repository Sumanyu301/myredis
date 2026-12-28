package com.myredis.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class RedisSet {

    public static final int DEFAULT_MAX_INTSET_ENTRIES = 512;
    public static final int DEFAULT_MAX_LISTPACK_ENTRIES = 128;
    public static final int DEFAULT_MAX_LISTPACK_VALUE = 64;

    private final int maxIntsetEntries;
    private final int maxListpackEntries;
    private final int maxListpackValue;
    private Intset intset;
    private Listpack listpack;
    private Set<String> hashtable;

    RedisSet() {
        this(DEFAULT_MAX_INTSET_ENTRIES, DEFAULT_MAX_LISTPACK_ENTRIES, DEFAULT_MAX_LISTPACK_VALUE);
    }

    RedisSet(int maxIntsetEntries, int maxListpackEntries, int maxListpackValue) {
        this.maxIntsetEntries = maxIntsetEntries;
        this.maxListpackEntries = maxListpackEntries;
        this.maxListpackValue = maxListpackValue;
        this.intset = new Intset();
    }

    public int encoding() {
        if (intset != null) {
            return TypeEncoding.ENCODING_INTSET;
        }
        if (listpack != null) {
            return TypeEncoding.ENCODING_LISTPACK;
        }
        return TypeEncoding.ENCODING_HT;
    }

    public int size() {
        if (intset != null) {
            return intset.size();
        }
        if (listpack != null) {
            return listpack.size();
        }
        return hashtable.size();
    }

    public boolean contains(String member) {
        if (intset != null) {
            return TypeEncoding.isCanonicalLong(member) && intset.contains(Long.parseLong(member));
        }
        if (listpack != null) {
            return listpack.values().contains(member);
        }
        return hashtable.contains(member);
    }

    public boolean add(String member) {
        if (intset != null) {
            if (TypeEncoding.isCanonicalLong(member)) {
                boolean added = intset.add(Long.parseLong(member));
                if (intset.size() > maxIntsetEntries) {
                    convertToHashtable();
                }
                return added;
            }
            if (intset.size() < maxListpackEntries && member.length() <= maxListpackValue) {
                convertIntsetToListpack();
            } else {
                convertToHashtable();
            }
        }
        if (listpack != null) {
            if (contains(member)) {
                return false;
            }
            if (listpack.size() < maxListpackEntries && member.length() <= maxListpackValue) {
                listpack.pushTail(member);
                return true;
            }
            convertToHashtable();
        }
        return hashtable.add(member);
    }

    public boolean remove(String member) {
        if (intset != null) {
            return TypeEncoding.isCanonicalLong(member) && intset.remove(Long.parseLong(member));
        }
        if (listpack != null) {
            return listpack.removeFirst(member);
        }
        return hashtable.remove(member);
    }

    public List<String> members() {
        if (intset != null) {
            List<String> members = new ArrayList<>(intset.size());
            for (long value : intset.values()) {
                members.add(Long.toString(value));
            }
            return members;
        }
        if (listpack != null) {
            return listpack.values();
        }
        return new ArrayList<>(hashtable);
    }

    private void convertIntsetToListpack() {
        listpack = new Listpack();
        for (long value : intset.values()) {
            listpack.pushTail(Long.toString(value));
        }
        intset = null;
    }

    private void convertToHashtable() {
        hashtable = new HashSet<>(members());
        intset = null;
        listpack = null;
    }
}
