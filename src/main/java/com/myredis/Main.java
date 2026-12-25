package com.myredis;

import com.myredis.config.Config;
import com.myredis.server.AsyncTcpServer;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class Main {

    private static final long SHUTDOWN_GRACE_SECONDS = 30;

    public static void main(String[] args) throws IOException {
        AsyncTcpServer server = new AsyncTcpServer(Config.HOST, Config.PORT);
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
