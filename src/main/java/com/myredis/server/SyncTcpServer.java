package com.myredis.server;

import com.myredis.config.Config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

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
        System.out.println("Loaded " + handler.replayAof() + " keys from " + Config.AOF_FILE);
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
        byte[] chunk = new byte[RequestHandler.READ_CHUNK_BYTES];
        Connection connection = new Connection();
        QueryBuffer pending = connection.buffer();

        for (int n = in.read(chunk); n != -1; n = in.read(chunk)) {
            pending.append(chunk, n);
            if (pending.size() > RequestHandler.MAX_QUERY_BUFFER_BYTES) {
                out.write(RequestHandler.queryBufferLimitReply());
                return;
            }
            out.write(handler.handle(pending, connection.transaction()));
        }
    }
}
