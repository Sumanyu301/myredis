package com.myredis.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;

public class SyncTcpServer {

    private final String host;
    private final int port;
    private final RequestHandler handler = RequestHandler.withSystemClock();
    private int connectionCount = 0;

    public SyncTcpServer(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public void run() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(port, 50, InetAddress.getByName(host))) {
            System.out.println("Sync server listening on " + host + ":" + port);

            for (;;) {
                try (Socket client = serverSocket.accept()) {
                    connectionCount++;
                    System.out.println("Client #" + connectionCount + " connected from " + client.getRemoteSocketAddress());
                    serve(client);
                    System.out.println("Client #" + connectionCount + " disconnected");
                } catch (IOException e) {
                    System.err.println("Client error: " + e.getMessage());
                }
            }
        }
    }

    private void serve(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        OutputStream out = client.getOutputStream();
        byte[] buffer = new byte[RequestHandler.MAX_READ_BYTES];

        for (int n = in.read(buffer); n != -1; n = in.read(buffer)) {
            out.write(handler.handle(Arrays.copyOf(buffer, n)));
        }
    }
}
