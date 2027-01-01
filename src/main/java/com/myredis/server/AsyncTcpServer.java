package com.myredis.server;

import com.myredis.config.ServerOptions;
import com.myredis.config.Config;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class AsyncTcpServer {

    private static final int MAX_CLIENTS = 20000;
    private static final long ACTIVE_EXPIRY_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long SUBSCRIBER_OUTPUT_LIMIT_BYTES = 32L * 1024 * 1024;

    private final String host;
    private final int port;
    private final RequestHandler handler;
    private final ByteBuffer readBuffer = ByteBuffer.allocate(RequestHandler.READ_CHUNK_BYTES);
    private final CountDownLatch listening = new CountDownLatch(1);
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile boolean shutdownRequested = false;
    private volatile Selector selector;
    private final Set<SelectionKey> awaitingFlush = new LinkedHashSet<>();
    private int concurrentClients = 0;

    public AsyncTcpServer(String host, int port) {
        this(host, port, RequestHandler.withSystemClock());
    }

    public static AsyncTcpServer create(ServerOptions options) {
        return new AsyncTcpServer(options.host(), options.port(), RequestHandler.create(options));
    }

    AsyncTcpServer(String host, int port, RequestHandler handler) {
        this.host = host;
        this.port = port;
        this.handler = handler;
    }

    public void requestShutdown() {
        shutdownRequested = true;
        Selector current = selector;
        if (current != null) {
            current.wakeup();
        }
    }

    public boolean awaitStopped(long timeout, TimeUnit unit) throws InterruptedException {
        return stopped.await(timeout, unit);
    }

    boolean awaitListening(long timeout, TimeUnit unit) throws InterruptedException {
        return listening.await(timeout, unit);
    }

    public void run() throws IOException {
        try {
            serveUntilShutdown();
        } finally {
            stopped.countDown();
        }
    }

    private void serveUntilShutdown() throws IOException {
        System.out.println("Loaded " + handler.replayAof() + " keys from the AOF");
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
            this.selector = selector;
            listening.countDown();

            // Deadline for the next expired-key cleanup. nanoTime is a monotonic stopwatch, so wall-clock jumps can't stall it.
            long nextExpiryCycleNanos = System.nanoTime() + ACTIVE_EXPIRY_INTERVAL_NANOS;
            while (!shutdownRequested) {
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
                handler.tick();

                // readyKeys: one key per registered socket that needs attention now, not the clients waiting to be accepted.
                // The server key means "someone is waiting, accept them"; a client key means "this client sent data".
                // The selector never clears this set, so each key is removed once handled.
                Iterator<SelectionKey> readyKeys = selector.selectedKeys().iterator();
                while (readyKeys.hasNext()) {
                    SelectionKey key = readyKeys.next();
                    readyKeys.remove();

                    if (key.isAcceptable()) {
                        accept(server, selector);
                    } else {
                        if (key.isValid() && key.isWritable()) {
                            flush(key);
                        }
                        if (key.isValid() && key.isReadable()) {
                            serve(key);
                        }
                    }
                }
                flushPushedMessages();
            }
            shutDown(selector);
        }
    }

    private void shutDown(Selector selector) throws IOException {
        System.out.println("Shutting down: flushing and fsyncing the AOF");
        int saved = handler.saveAof();
        for (SelectionKey key : selector.keys()) {
            if (key.channel() instanceof SocketChannel) {
                disconnect(key);
            }
        }
        System.out.println("Saved " + saved + " keys. Bye!");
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
            SelectionKey key = client.register(selector, SelectionKey.OP_READ);
            key.attach(new Connection(connection -> awaitingFlush.add(key)));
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

            Connection connection = (Connection) key.attachment();
            QueryBuffer pending = connection.buffer();
            pending.append(readBuffer.array(), n);
            if (pending.size() > RequestHandler.MAX_QUERY_BUFFER_BYTES) {
                connection.enqueue(RequestHandler.queryBufferLimitReply());
                connection.writeTo(client);
                disconnect(key);
                return;
            }
            connection.enqueue(handler.handle(pending, connection.transaction(), connection.subscriber()));
            flush(key);
        } catch (IOException e) {
            disconnect(key);
        }
    }

    private void flushPushedMessages() {
        for (SelectionKey key : List.copyOf(awaitingFlush)) {
            awaitingFlush.remove(key);
            if (key.isValid()) {
                flush(key);
            }
        }
    }

    private void flush(SelectionKey key) {
        Connection connection = (Connection) key.attachment();
        try {
            if (connection.writeTo((SocketChannel) key.channel())) {
                key.interestOps(SelectionKey.OP_READ);
            } else if (connection.subscriber().isSubscribed()
                    && connection.pendingBytes() > SUBSCRIBER_OUTPUT_LIMIT_BYTES) {
                System.out.println("Disconnecting a subscriber that is "
                        + connection.pendingBytes() + " bytes behind");
                disconnect(key);
            } else {
                key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
            }
        } catch (IOException e) {
            disconnect(key);
        }
    }

    private void disconnect(SelectionKey key) {
        if (!key.isValid()) {
            return;
        }
        if (key.attachment() instanceof Connection connection) {
            handler.forget(connection.transaction(), connection.subscriber());
        }
        awaitingFlush.remove(key);
        key.cancel();
        try {
            key.channel().close();
        } catch (IOException ignored) {
        }
        concurrentClients--;
        System.out.println("Client disconnected (concurrent clients: " + concurrentClients + ")");
    }
}
