package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

final class Quicklist {

    private static final int INSERT_ESTIMATE_OVERHEAD = 8;

    private static final class Node {
        final Listpack listpack;
        Node prev;
        Node next;

        Node(Listpack listpack) {
            this.listpack = listpack;
        }
    }

    private final int maxNodeBytes;
    private Node head;
    private Node tail;
    private int nodeCount;
    private int size;

    Quicklist(int maxNodeBytes) {
        this.maxNodeBytes = maxNodeBytes;
    }

    static Quicklist wrapping(Listpack listpack, int maxNodeBytes) {
        Quicklist quicklist = new Quicklist(maxNodeBytes);
        quicklist.linkAtTail(new Node(listpack));
        quicklist.size = listpack.size();
        return quicklist;
    }

    int size() {
        return size;
    }

    int nodeCount() {
        return nodeCount;
    }

    void pushHead(String value) {
        if (head == null || !fits(head, value)) {
            linkAtHead(new Node(new Listpack()));
        }
        head.listpack.pushHead(value);
        size++;
    }

    void pushTail(String value) {
        if (tail == null || !fits(tail, value)) {
            linkAtTail(new Node(new Listpack()));
        }
        tail.listpack.pushTail(value);
        size++;
    }

    String popHead() {
        if (head == null) {
            return null;
        }
        Node node = head;
        String value = node.listpack.popHead();
        size--;
        if (node.listpack.isEmpty()) {
            unlink(node);
        }
        return value;
    }

    String popTail() {
        if (tail == null) {
            return null;
        }
        Node node = tail;
        String value = node.listpack.popTail();
        size--;
        if (node.listpack.isEmpty()) {
            unlink(node);
        }
        return value;
    }

    List<String> values() {
        List<String> values = new ArrayList<>(size);
        for (Node node = head; node != null; node = node.next) {
            values.addAll(node.listpack.values());
        }
        return values;
    }

    List<String> range(int from, int to) {
        List<String> values = new ArrayList<>(to - from + 1);
        int index = 0;
        for (Node node = head; node != null && index <= to; node = node.next) {
            int count = node.listpack.size();
            if (index + count > from) {
                List<String> nodeValues = node.listpack.values();
                int first = Math.max(0, from - index);
                int last = Math.min(count - 1, to - index);
                values.addAll(nodeValues.subList(first, last + 1));
            }
            index += count;
        }
        return values;
    }

    Listpack soleListpackIfAtMost(int bytes) {
        if (nodeCount == 1 && head.listpack.totalBytes() <= bytes) {
            return head.listpack;
        }
        return null;
    }

    private boolean fits(Node node, String value) {
        return node.listpack.totalBytes() + value.length() + INSERT_ESTIMATE_OVERHEAD <= maxNodeBytes;
    }

    private void linkAtHead(Node node) {
        node.next = head;
        if (head != null) {
            head.prev = node;
        } else {
            tail = node;
        }
        head = node;
        nodeCount++;
    }

    private void linkAtTail(Node node) {
        node.prev = tail;
        if (tail != null) {
            tail.next = node;
        } else {
            head = node;
        }
        tail = node;
        nodeCount++;
    }

    private void unlink(Node node) {
        if (node.prev != null) {
            node.prev.next = node.next;
        } else {
            head = node.next;
        }
        if (node.next != null) {
            node.next.prev = node.prev;
        } else {
            tail = node.prev;
        }
        nodeCount--;
    }
}
