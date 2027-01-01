package com.myredis.server;

import com.myredis.core.Subscriber;
import com.myredis.core.Transaction;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.function.Consumer;

final class Connection {

    private final QueryBuffer buffer = new QueryBuffer();
    private final Transaction transaction = new Transaction();
    private final Subscriber subscriber;
    private final ArrayDeque<ByteBuffer> output = new ArrayDeque<>();
    private long pendingBytes;

    Connection() {
        this(connection -> {
        });
    }

    Connection(Consumer<Connection> onPushedMessage) {
        this.subscriber = new Subscriber(message -> {
            enqueue(message);
            onPushedMessage.accept(this);
        });
    }

    QueryBuffer buffer() {
        return buffer;
    }

    Transaction transaction() {
        return transaction;
    }

    Subscriber subscriber() {
        return subscriber;
    }

    void enqueue(byte[] bytes) {
        if (bytes.length > 0) {
            output.add(ByteBuffer.wrap(bytes));
            pendingBytes += bytes.length;
        }
    }

    long pendingBytes() {
        return pendingBytes;
    }

    boolean writeTo(SocketChannel channel) throws IOException {
        while (!output.isEmpty()) {
            ByteBuffer head = output.peek();
            pendingBytes -= channel.write(head);
            if (head.hasRemaining()) {
                return false;
            }
            output.poll();
        }
        return true;
    }
}
