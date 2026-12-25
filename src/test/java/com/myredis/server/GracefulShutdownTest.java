package com.myredis.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GracefulShutdownTest {

    @TempDir
    Path dir;

    private AsyncTcpServer server;
    private Thread serverThread;

    @AfterEach
    void stopServer() throws InterruptedException {
        server.requestShutdown();
        serverThread.join(5_000);
    }

    @Test
    void shutdownSavesEveryKeyToTheAofAndClosesClients() throws Exception {
        Path aofFile = dir.resolve("shutdown.aof");
        int port = start(aofFile);

        try (Socket client = connect(port)) {
            send(client, "*3\r\n$3\r\nSET\r\n$1\r\na\r\n$1\r\n1\r\n");
            assertEquals("+OK\r\n", read(client, 5));

            server.requestShutdown();

            assertTrue(server.awaitStopped(5, TimeUnit.SECONDS));
            assertEquals(-1, client.getInputStream().read());
        }
        assertTrue(Files.readString(aofFile, ISO_8859_1).contains("$1\r\na\r\n$1\r\n1\r\n"));
    }

    @Test
    void shutdownWaitsForTheRunningCommandToFinish() throws Exception {
        int port = start(dir.resolve("busy.aof"));

        try (Socket client = connect(port)) {
            send(client, "*3\r\n$5\r\nDEBUG\r\n$5\r\nSLEEP\r\n$1\r\n1\r\n");
            Thread.sleep(200);

            server.requestShutdown();

            assertEquals("+OK\r\n", read(client, 5));
            assertTrue(server.awaitStopped(5, TimeUnit.SECONDS));
        }
    }

    private int start(Path aofFile) throws IOException, InterruptedException {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        server = new AsyncTcpServer("127.0.0.1", port, RequestHandler.withSystemClock(aofFile));
        serverThread = Thread.ofPlatform().start(() -> {
            try {
                server.run();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        assertTrue(server.awaitListening(5, TimeUnit.SECONDS));
        return port;
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5_000);
        return socket;
    }

    private static void send(Socket socket, String resp) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(resp.getBytes(ISO_8859_1));
        out.flush();
    }

    private static String read(Socket socket, int length) throws IOException {
        InputStream in = socket.getInputStream();
        return new String(in.readNBytes(length), ISO_8859_1);
    }
}
