package com.myredis;

import com.myredis.config.ServerOptions;
import com.myredis.server.AsyncTcpServer;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class Main {

    private static final long SHUTDOWN_GRACE_SECONDS = 30;

    public static void main(String[] args) throws IOException {
        ServerOptions options;
        try {
            options = ServerOptions.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(args.length > 0 && (args[0].equals("--help") || args[0].equals("-h")) ? 0 : 2);
            return;
        }
        AsyncTcpServer server = AsyncTcpServer.create(options);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.requestShutdown();
            try {
                if (!server.awaitStopped(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                    System.err.println("Gave up waiting for the event loop to finish");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "shutdown-hook"));
        server.run();
    }
}
