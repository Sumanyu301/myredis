package com.myredis.server;

import com.myredis.core.Eval;
import com.myredis.core.RedisCmd;
import com.myredis.core.Resp;

final class RequestHandler {

    static final int MAX_READ_BYTES = 512;

    private RequestHandler() {}

    static byte[] handle(byte[] request) {
        try {
            RedisCmd cmd = RedisCmd.fromTokens(Resp.decodeArrayString(request));
            return Eval.evalAndRespond(cmd);
        } catch (IllegalArgumentException e) {
            return Resp.encodeError("ERR " + e.getMessage());
        }
    }
}
