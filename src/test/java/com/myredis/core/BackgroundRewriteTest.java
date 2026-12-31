package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundRewriteTest {

    @TempDir
    Path dir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final List<Runnable> pendingWrites = new ArrayList<>();

    @Test
    void theRewriteRepliesAtOnceAndWritesLater() throws IOException {
        Path file = dir.resolve("later.aof");
        Aof aof = new Aof(file, pendingWrites::add);
        Eval eval = evalWith(aof);
        run(eval, "SET", "k", "v");

        assertEquals("+Background append only file rewriting started\r\n", run(eval, "BGREWRITEAOF"));
        assertFalse(Files.exists(file.resolveSibling("later.aof.tmp")));

        pendingWrites.forEach(Runnable::run);
        aof.tick(store);
        assertTrue(Files.exists(file));
    }

    @Test
    void writesMadeDuringTheRewriteAreAppendedAfterTheSnapshot() throws IOException {
        Path file = dir.resolve("snapshot.aof");
        Aof aof = new Aof(file, pendingWrites::add);
        Eval eval = evalWith(aof);
        run(eval, "SET", "before", "1");
        run(eval, "RPUSH", "q", "a");
        run(eval, "BGREWRITEAOF");

        run(eval, "SET", "after", "2");
        run(eval, "RPUSH", "q", "b");
        pendingWrites.forEach(Runnable::run);
        aof.tick(store);

        String saved = Files.readString(file, ISO_8859_1);
        int snapshotEnd = saved.indexOf("*3\r\n$5\r\nRPUSH\r\n$1\r\nq\r\n$1\r\na\r\n");
        assertTrue(saved.indexOf("before") >= 0 && snapshotEnd >= 0);
        assertTrue(saved.indexOf("after") > snapshotEnd);
        assertTrue(saved.endsWith("*3\r\n$5\r\nRPUSH\r\n$1\r\nq\r\n$1\r\nb\r\n"));
    }

    @Test
    void onlyOneRewriteRunsAtATime() throws IOException {
        Aof aof = new Aof(dir.resolve("once.aof"), pendingWrites::add);
        Eval eval = evalWith(aof);
        run(eval, "BGREWRITEAOF");

        assertTrue(aof.isRewriting());
        assertEquals("-ERR Background append only file rewriting already in progress\r\n", run(eval, "BGREWRITEAOF"));

        pendingWrites.forEach(Runnable::run);
        assertFalse(aof.isRewriting());
        aof.tick(store);
    }

    @Test
    void aSlowBackgroundRewriteCannotOverwriteANewerSave() throws Exception {
        Path file = dir.resolve("race.aof");
        Aof aof = new Aof(file, task -> Thread.ofPlatform().start(() -> {
            sleep(300);
            task.run();
        }));
        Eval eval = evalWith(aof);
        run(eval, "SET", "old", "1");
        run(eval, "BGREWRITEAOF");
        run(eval, "SET", "new", "2");

        aof.awaitBackgroundRewrite();
        aof.rewrite(store);
        sleep(400);

        assertTrue(Files.readString(file, ISO_8859_1).contains("new"));
    }

    private Eval evalWith(Aof aof) {
        return new Eval(store, clock, aof);
    }

    private static String run(Eval eval, String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
