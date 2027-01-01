package com.myredis.server;

import com.myredis.config.Config;
import com.myredis.config.ServerOptions;
import com.myredis.core.Aof;
import com.myredis.core.Eval;
import com.myredis.core.RedisCmd;
import com.myredis.core.Resp;
import com.myredis.core.Store;
import com.myredis.core.Subscriber;
import com.myredis.core.Transaction;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.random.RandomGenerator;

final class RequestHandler {

    static final int READ_CHUNK_BYTES = 512;
    static final int MAX_QUERY_BUFFER_BYTES = 16 * 1024 * 1024;

    private final Store store;
    private final Eval eval;
    private final Aof aof;

    RequestHandler(Store store, Eval eval, Aof aof) {
        this.store = store;
        this.eval = eval;
        this.aof = aof;
    }

    static RequestHandler withSystemClock() {
        return create(ServerOptions.defaults());
    }

    static RequestHandler withSystemClock(Path aofFile) {
        ServerOptions defaults = ServerOptions.defaults();
        return create(new ServerOptions(defaults.host(), defaults.port(), defaults.keysLimit(),
                defaults.evictionPolicy(), aofFile, defaults.fsyncPolicy()));
    }

    static RequestHandler create(ServerOptions options) {
        InstantSource clock = InstantSource.system();
        Store store = new Store(clock, RandomGenerator.getDefault(), options.effectiveKeysLimit(),
                options.evictionPolicy(), Config.EVICTION_RATIO);
        Aof aof = new Aof(options.aofFile());
        aof.setFsyncPolicy(options.fsyncPolicy());
        return new RequestHandler(store, new Eval(store, clock, aof), aof);
    }

    byte[] handle(QueryBuffer buffer) {
        return handle(buffer, new Transaction());
    }

    byte[] handle(QueryBuffer buffer, Transaction transaction) {
        return handle(buffer, transaction, Subscriber.discarding());
    }

    byte[] handle(QueryBuffer buffer, Transaction transaction, Subscriber subscriber) {
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        byte[] data = buffer.bytes();
        int consumed = 0;
        while (consumed < data.length) {
            if (data[consumed] == '\r' || data[consumed] == '\n') {
                consumed++;
                continue;
            }
            Resp.Decoded decoded;
            try {
                decoded = Resp.decodeOne(data, consumed);
            } catch (Resp.IncompleteException e) {
                break;
            } catch (IllegalArgumentException e) {
                replies.writeBytes(Resp.encodeError("ERR Protocol error: " + e.getMessage()));
                consumed = data.length;
                break;
            }
            consumed += decoded.delta();
            replies.writeBytes(execute(decoded.value(), transaction, subscriber));
        }
        buffer.discard(consumed);
        tick();
        return replies.toByteArray();
    }

    int replayAof() throws IOException {
        byte[] bytes = aof.read();
        Transaction transaction = new Transaction();
        int consumed = 0;
        int transactionStart = -1;
        eval.setLoading(true);
        try {
            while (consumed < bytes.length) {
                if (bytes[consumed] == '\r' || bytes[consumed] == '\n') {
                    consumed++;
                    continue;
                }
                Resp.Decoded decoded;
                try {
                    decoded = Resp.decodeOne(bytes, consumed);
                } catch (IllegalArgumentException e) {
                    break;
                }
                RedisCmd cmd = RedisCmd.fromTokens(Resp.toArrayString(decoded.value()));
                if (cmd.cmd().equals("MULTI")) {
                    transactionStart = consumed;
                }
                eval.evalAndRespond(cmd, transaction);
                consumed += decoded.delta();
                if (cmd.cmd().equals("EXEC")) {
                    transactionStart = -1;
                }
            }
        } finally {
            eval.setLoading(false);
        }
        int valid = transactionStart >= 0 ? transactionStart : consumed;
        if (valid < bytes.length) {
            System.out.println("!!! The AOF ends with " + (bytes.length - valid)
                    + " bytes of an unfinished write; truncating it to the last complete command");
            aof.truncate(valid);
        } else {
            aof.markLoaded();
        }
        return store.size();
    }

    void tick() {
        try {
            aof.tick(store);
        } catch (IOException e) {
            throw new UncheckedIOException("AOF tick failed", e);
        }
    }

    void forget(Transaction transaction, Subscriber subscriber) {
        eval.forget(transaction);
        eval.forget(subscriber);
    }

    private byte[] execute(Object value, Transaction transaction, Subscriber subscriber) {
        try {
            return eval.evalAndRespond(RedisCmd.fromTokens(Resp.toArrayString(value)), transaction, subscriber);
        } catch (IllegalArgumentException e) {
            return Resp.encodeError("ERR " + e.getMessage());
        }
    }

    static byte[] queryBufferLimitReply() {
        return Resp.encodeError("ERR Protocol error: query buffer limit exceeded");
    }

    int deleteExpiredKeys() {
        return store.deleteExpiredKeys();
    }

    int saveAof() throws IOException {
        aof.syncAndClose();
        return store.size();
    }

    int keyCount() {
        return store.size();
    }
}
