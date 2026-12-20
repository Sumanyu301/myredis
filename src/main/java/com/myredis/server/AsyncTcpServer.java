package com.myredis.server;

import com.myredis.config.Config;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

public class AsyncTcpServer {

    private static final int MAX_CLIENTS = 20000;
    private static final long ACTIVE_EXPIRY_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final String host;
    private final int port;
    private final RequestHandler handler = RequestHandler.withSystemClock();
    private final ByteBuffer readBuffer = ByteBuffer.allocate(RequestHandler.READ_CHUNK_BYTES);
    private int concurrentClients = 0;

    public AsyncTcpServer(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public void run() throws IOException {
        System.out.println("Loaded " + handler.replayAof() + " keys from " + Config.AOF_FILE);
        // Selector watches many channels and reports which are ready. It is Java's cross-platform wrapper over the OS
        // readiness API (kqueue on macOS, epoll on Linux, wepoll on Windows), so this code runs unchanged on each.
        try (Selector selector = Selector.open();
             ServerSocketChannel server = ServerSocketChannel.open()) {

            // Does both OS steps: bind() claims host:port, then listen() starts queueing up to MAX_CLIENTS pending connections.
            server.bind(new InetSocketAddress(host, port), MAX_CLIENTS);
            server.configureBlocking(false);
            server.register(selector, SelectionKey.OP_ACCEPT);

            System.out.println("Async server listening on " + host + ":" + port
                    + " using " + selector.getClass().getSimpleName());

            // Deadline for the next expired-key cleanup. nanoTime is a monotonic stopwatch, so wall-clock jumps can't stall it.
            long nextExpiryCycleNanos = System.nanoTime() + ACTIVE_EXPIRY_INTERVAL_NANOS;
            for (;;) {
                // Ask the kernel which registered sockets are ready, sleeping until one is or the cleanup deadline hits.
                // Ready sockets land in selectedKeys(). select(0) would sleep forever, so selectNow() checks once instead.
                long waitMillis = TimeUnit.NANOSECONDS.toMillis(nextExpiryCycleNanos - System.nanoTime());
                if (waitMillis > 0) {
                    selector.select(waitMillis);
                } else {
                    selector.selectNow();
                }

                // If the cleanup deadline has passed, delete expired keys and set the next deadline 100 ms out.
                // Written as (now - deadline >= 0) because that stays correct even if nanoTime overflows.
                if (System.nanoTime() - nextExpiryCycleNanos >= 0) {
                    deleteExpiredKeys();
                    nextExpiryCycleNanos = System.nanoTime() + ACTIVE_EXPIRY_INTERVAL_NANOS;
                }

                // readyKeys: one key per registered socket that needs attention now, not the clients waiting to be accepted.
                // The server key means "someone is waiting, accept them"; a client key means "this client sent data".
                // The selector never clears this set, so each key is removed once handled.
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
            client.register(selector, SelectionKey.OP_READ, new QueryBuffer());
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

            QueryBuffer pending = (QueryBuffer) key.attachment();
            pending.append(readBuffer.array(), n);
            if (pending.size() > RequestHandler.MAX_QUERY_BUFFER_BYTES) {
                writeFully(client, RequestHandler.queryBufferLimitReply());
                disconnect(key);
                return;
            }
            writeFully(client, handler.handle(pending));
        } catch (IOException e) {
            disconnect(key);
        }
    }

    private static void writeFully(SocketChannel client, byte[] bytes) throws IOException {
        ByteBuffer reply = ByteBuffer.wrap(bytes);
        while (reply.hasRemaining()) {
            client.write(reply);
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
