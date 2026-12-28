package com.myredis.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

final class Skiplist {

    static final int MAX_LEVEL = 32;
    static final double LEVEL_UP_PROBABILITY = 0.25;

    record Entry(String member, double score) {
    }

    private static final class Node {
        final String member;
        final double score;
        final Node[] forward;
        final int[] span;
        Node backward;

        Node(String member, double score, int level) {
            this.member = member;
            this.score = score;
            this.forward = new Node[level];
            this.span = new int[level];
        }
    }

    private final Random random;
    private final Node head = new Node(null, 0, MAX_LEVEL);
    private Node tail;
    private int level = 1;
    private int size;

    Skiplist(Random random) {
        this.random = random;
    }

    int size() {
        return size;
    }

    int level() {
        return level;
    }

    void insert(String member, double score) {
        Node[] update = new Node[MAX_LEVEL];
        int[] rank = new int[MAX_LEVEL];
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            rank[i] = i == level - 1 ? 0 : rank[i + 1];
            while (x.forward[i] != null && comesBefore(x.forward[i], score, member)) {
                rank[i] += x.span[i];
                x = x.forward[i];
            }
            update[i] = x;
        }
        int newLevel = randomLevel();
        if (newLevel > level) {
            for (int i = level; i < newLevel; i++) {
                rank[i] = 0;
                update[i] = head;
                update[i].span[i] = size;
            }
            level = newLevel;
        }
        Node node = new Node(member, score, newLevel);
        for (int i = 0; i < newLevel; i++) {
            node.forward[i] = update[i].forward[i];
            update[i].forward[i] = node;
            node.span[i] = update[i].span[i] - (rank[0] - rank[i]);
            update[i].span[i] = (rank[0] - rank[i]) + 1;
        }
        for (int i = newLevel; i < level; i++) {
            update[i].span[i]++;
        }
        node.backward = update[0] == head ? null : update[0];
        if (node.forward[0] != null) {
            node.forward[0].backward = node;
        } else {
            tail = node;
        }
        size++;
    }

    boolean delete(String member, double score) {
        Node[] update = new Node[MAX_LEVEL];
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && comesBefore(x.forward[i], score, member)) {
                x = x.forward[i];
            }
            update[i] = x;
        }
        Node target = x.forward[0];
        if (target == null || target.score != score || !target.member.equals(member)) {
            return false;
        }
        for (int i = 0; i < level; i++) {
            if (update[i].forward[i] == target) {
                update[i].span[i] += target.span[i] - 1;
                update[i].forward[i] = target.forward[i];
            } else {
                update[i].span[i]--;
            }
        }
        if (target.forward[0] != null) {
            target.forward[0].backward = target.backward;
        } else {
            tail = target.backward;
        }
        while (level > 1 && head.forward[level - 1] == null) {
            level--;
        }
        size--;
        return true;
    }

    int rank(String member, double score) {
        int rank = 0;
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && !comesBefore(score, member, x.forward[i])) {
                rank += x.span[i];
                x = x.forward[i];
            }
            if (x != head && x.member.equals(member)) {
                return rank - 1;
            }
        }
        return -1;
    }

    List<Entry> rangeByRank(int from, int to) {
        List<Entry> entries = new ArrayList<>(to - from + 1);
        for (Node x = nodeAtRank(from); x != null && entries.size() <= to - from; x = x.forward[0]) {
            entries.add(new Entry(x.member, x.score));
        }
        return entries;
    }

    List<Entry> rangeByScore(ScoreRange range) {
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && range.isBelow(x.forward[i].score)) {
                x = x.forward[i];
            }
        }
        List<Entry> entries = new ArrayList<>();
        for (x = x.forward[0]; x != null && !range.isAbove(x.score); x = x.forward[0]) {
            entries.add(new Entry(x.member, x.score));
        }
        return entries;
    }

    List<Entry> entries() {
        return size == 0 ? List.of() : rangeByRank(0, size - 1);
    }

    private Node nodeAtRank(int rank) {
        int traversed = 0;
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && traversed + x.span[i] <= rank + 1) {
                traversed += x.span[i];
                x = x.forward[i];
            }
            if (traversed == rank + 1) {
                return x;
            }
        }
        return null;
    }

    private int randomLevel() {
        int newLevel = 1;
        while (newLevel < MAX_LEVEL && random.nextDouble() < LEVEL_UP_PROBABILITY) {
            newLevel++;
        }
        return newLevel;
    }

    private static boolean comesBefore(Node node, double score, String member) {
        return node.score < score || (node.score == score && node.member.compareTo(member) < 0);
    }

    private static boolean comesBefore(double score, String member, Node node) {
        return score < node.score || (score == node.score && member.compareTo(node.member) < 0);
    }
}
