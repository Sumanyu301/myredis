package com.myredis.server;

import com.myredis.config.Config;
import com.myredis.core.Eval;
import com.myredis.core.RedisCmd;
import com.myredis.core.Resp;
import com.myredis.core.Store;

import java.time.InstantSource;
import java.util.random.RandomGenerator;

final class RequestHandler {

    static final int MAX_READ_BYTES = 512;

    private final Store store;
    private final Eval eval;

    RequestHandler(Store store, Eval eval) {
        this.store = store;
        this.eval = eval;
    }

    static RequestHandler withSystemClock() {
        InstantSource clock = InstantSource.system();
        Store store = new Store(clock, RandomGenerator.getDefault(), Config.KEYS_LIMIT);
        return new RequestHandler(store, new Eval(store, clock));
    }

    byte[] handle(byte[] request) {
        try {
            RedisCmd cmd = RedisCmd.fromTokens(Resp.decodeArrayString(request));
            return eval.evalAndRespond(cmd);
        } catch (IllegalArgumentException e) {
            return Resp.encodeError("ERR " + e.getMessage());
        }
    }

    int deleteExpiredKeys() {
        return store.deleteExpiredKeys();
    }

    int keyCount() {
        return store.size();
    }
}
