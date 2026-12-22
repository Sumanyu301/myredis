package com.myredis.storm;

import com.myredis.config.Config;
import com.myredis.core.Resp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

public final class StormSet {

    private static final int CONNECTIONS = 5;
    private static final long PAUSE_BETWEEN_WRITES_MILLIS = 500;
    private static final int KEY_SPACE = 5_000_000;

    private StormSet() {}

    public static void main(String[] args) throws InterruptedException {
        Thread[] clients = new Thread[CONNECTIONS];
        for (int i = 0; i < CONNECTIONS; i++) {
            clients[i] = Thread.ofVirtual().start(StormSet::fireSets);
        }
        for (Thread client : clients) {
            client.join();
        }
    }

    private static void fireSets() {
        try (Socket socket = new Socket("localhost", Config.PORT)) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            byte[] reply = new byte[512];
            while (true) {
                long token = ThreadLocalRandom.current().nextLong(KEY_SPACE);
                String key = "k" + token;
                out.write(Resp.encodeArray(List.of("SET", key, Long.toString(token))));
                out.flush();
                if (in.read(reply) < 0) {
                    return;
                }
                System.out.println("SET " + key + " " + token);
                Thread.sleep(PAUSE_BETWEEN_WRITES_MILLIS);
            }
        } catch (IOException | InterruptedException e) {
            System.err.println("storm client stopped: " + e.getMessage());
        }
    }
}
