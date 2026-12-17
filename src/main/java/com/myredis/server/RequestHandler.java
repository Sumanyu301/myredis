package com.myredis.server;

import com.myredis.core.Eval;
import com.myredis.core.RedisCmd;
import com.myredis.core.Resp;
import com.myredis.core.Store;

import java.time.InstantSource;

final class RequestHandler {

    static final int MAX_READ_BYTES = 512;

    private final Eval eval;

    RequestHandler(Eval eval) {
        this.eval = eval;
    }

    static RequestHandler withSystemClock() {
        return new RequestHandler(new Eval(new Store(InstantSource.system()), InstantSource.system()));
    }

    byte[] handle(byte[] request) {
        try {
            RedisCmd cmd = RedisCmd.fromTokens(Resp.decodeArrayString(request));
            return eval.evalAndRespond(cmd);
        } catch (IllegalArgumentException e) {
            return Resp.encodeError("ERR " + e.getMessage());
        }
    }
}
