package com.myredis;

import com.myredis.config.Config;
import com.myredis.server.AsyncTcpServer;

import java.io.IOException;

public class Main {

    public static void main(String[] args) throws IOException {
        new AsyncTcpServer(Config.HOST, Config.PORT).run();
    }
}
