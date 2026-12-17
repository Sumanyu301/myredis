package com.myredis.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

public class AsyncTcpServer {

    private static final int MAX_CLIENTS = 20000;
    private static final long ACTIVE_EXPIRY_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final String host;
    private final int port;
    private final RequestHandler handler = RequestHandler.withSystemClock();
    private final ByteBuffer readBuffer = ByteBuffer.allocate(RequestHandler.MAX_READ_BYTES);
    private int concurrentClients = 0;

    public AsyncTcpServer(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public void run() throws IOException {
        try (Selector selector = Selector.open();
             ServerSocketChannel server = ServerSocketChannel.open()) {

            server.bind(new InetSocketAddress(host, port), MAX_CLIENTS);
            server.configureBlocking(false);
            server.register(selector, SelectionKey.OP_ACCEPT);

            System.out.println("Async server listening on " + host + ":" + port
                    + " using " + selector.getClass().getSimpleName());

            long nextExpiryCycleNanos = System.nanoTime() + ACTIVE_EXPIRY_INTERVAL_NANOS;
            for (;;) {
                long waitMillis = TimeUnit.NANOSECONDS.toMillis(nextExpiryCycleNanos - System.nanoTime());
                if (waitMillis > 0) {
                    selector.select(waitMillis);
                } else {
                    selector.selectNow();
                }

                if (System.nanoTime() - nextExpiryCycleNanos >= 0) {
                    deleteExpiredKeys();
                    nextExpiryCycleNanos = System.nanoTime() + ACTIVE_EXPIRY_INTERVAL_NANOS;
                }

                Iterator<SelectionKey> readyKeys = selector.selectedKeys().iterator();
                while (readyKeys.hasNext()) {
                    SelectionKey key = readyKeys.next();
                    readyKeys.remove();

                    if (key.isAcceptable()) {
                        accept(server, selector);
                    } else if (key.isReadable()) {
                        serve(key);
                    }
                }
            }
        }
    }

    private void deleteExpiredKeys() {
        int deleted = handler.deleteExpiredKeys();
        if (deleted > 0) {
            System.out.println("Actively deleted " + deleted + " expired keys (keys left: " + handler.keyCount() + ")");
        }
    }

    private void accept(ServerSocketChannel server, Selector selector) {
        try {
            SocketChannel client = server.accept();
            if (client == null) {
                return;
            }
            client.configureBlocking(false);
            client.register(selector, SelectionKey.OP_READ);
            concurrentClients++;
            System.out.println("Client connected from " + client.getRemoteAddress()
                    + " (concurrent clients: " + concurrentClients + ")");
        } catch (IOException e) {
            System.err.println("Accept error: " + e.getMessage());
        }
    }

    private void serve(SelectionKey key) {
        SocketChannel client = (SocketChannel) key.channel();
        try {
            readBuffer.clear();
            int n = client.read(readBuffer);
            if (n == -1) {
                disconnect(key);
                return;
            }
            if (n == 0) {
                return;
            }

            byte[] request = Arrays.copyOf(readBuffer.array(), n);
            ByteBuffer reply = ByteBuffer.wrap(handler.handle(request));
            while (reply.hasRemaining()) {
                client.write(reply);
            }
        } catch (IOException e) {
            disconnect(key);
        }
    }

    private void disconnect(SelectionKey key) {
        key.cancel();
        try {
            key.channel().close();
        } catch (IOException ignored) {
        }
        concurrentClients--;
        System.out.println("Client disconnected (concurrent clients: " + concurrentClients + ")");
    }
}
