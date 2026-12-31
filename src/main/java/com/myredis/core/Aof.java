package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

public final class Aof {

    public enum FsyncPolicy { ALWAYS, EVERYSEC, NO }

    static final long AUTO_REWRITE_MIN_BYTES = 64L * 1024 * 1024;
    static final int AUTO_REWRITE_PERCENTAGE = 100;
    private static final long FSYNC_INTERVAL_MILLIS = 1000;

    private final Path path;
    private final Executor writer;
    private final Executor fsyncer;
    private final LongSupplier millis;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private FileChannel channel;
    private FsyncPolicy fsyncPolicy = FsyncPolicy.EVERYSEC;
    private long autoRewriteMinBytes = AUTO_REWRITE_MIN_BYTES;
    private long sizeAfterLastRewrite;
    private long lastFsyncMillis;
    private boolean unsyncedWrites;
    private CompletableFuture<Void> fsyncInFlight = CompletableFuture.completedFuture(null);
    private CompletableFuture<Void> backgroundRewrite = CompletableFuture.completedFuture(null);
    private ByteArrayOutputStream rewriteBuffer;

    public Aof(Path path) {
        this(path, daemon("aof-rewriter"), daemon("aof-fsync"), System::currentTimeMillis);
    }

    public Aof(Path path, Executor writer) {
        this(path, writer, Runnable::run, System::currentTimeMillis);
    }

    public Aof(Path path, Executor writer, Executor fsyncer, LongSupplier millis) {
        this.path = path;
        this.writer = writer;
        this.fsyncer = fsyncer;
        this.millis = millis;
    }

    private static Executor daemon(String name) {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().name(name).daemon(true).factory());
    }

    public void setFsyncPolicy(FsyncPolicy policy) {
        this.fsyncPolicy = policy;
    }

    public FsyncPolicy fsyncPolicy() {
        return fsyncPolicy;
    }

    public void setAutoRewriteMinBytes(long bytes) {
        this.autoRewriteMinBytes = bytes;
    }

    public void append(List<String> command) {
        byte[] encoded = Resp.encodeArray(command);
        pending.writeBytes(encoded);
        if (rewriteBuffer != null) {
            rewriteBuffer.writeBytes(encoded);
        }
    }

    public void flush() throws IOException {
        if (pending.size() > 0) {
            writeFully(openChannel(), pending.toByteArray());
            pending.reset();
            unsyncedWrites = true;
        }
        if (fsyncPolicy == FsyncPolicy.ALWAYS && unsyncedWrites) {
            channel.force(false);
            unsyncedWrites = false;
            lastFsyncMillis = millis.getAsLong();
        }
    }

    public void tick(Store store) throws IOException {
        flush();
        if (backgroundRewrite.isDone() && rewriteBuffer != null) {
            finishBackgroundRewrite();
        }
        long now = millis.getAsLong();
        if (fsyncPolicy == FsyncPolicy.EVERYSEC && unsyncedWrites && fsyncInFlight.isDone()
                && now - lastFsyncMillis >= FSYNC_INTERVAL_MILLIS) {
            FileChannel syncing = channel;
            unsyncedWrites = false;
            lastFsyncMillis = now;
            fsyncInFlight = CompletableFuture.runAsync(() -> forceUnchecked(syncing), fsyncer);
        }
        if (shouldAutoRewrite()) {
            System.out.println("Starting automatic AOF rewrite: " + size() + " bytes, "
                    + sizeAfterLastRewrite + " after the last rewrite");
            rewriteInBackground(store);
        }
    }

    private boolean shouldAutoRewrite() throws IOException {
        if (isRewriting() || rewriteBuffer != null) {
            return false;
        }
        long size = size();
        long base = Math.max(1, sizeAfterLastRewrite);
        return size >= autoRewriteMinBytes && (size - base) * 100 / base >= AUTO_REWRITE_PERCENTAGE;
    }

    public void syncAndClose() throws IOException {
        awaitBackgroundRewrite();
        if (rewriteBuffer != null) {
            finishBackgroundRewrite();
        }
        flush();
        fsyncInFlight.join();
        if (channel != null) {
            channel.force(false);
            channel.close();
            channel = null;
        }
    }

    public long size() throws IOException {
        return Files.exists(path) ? Files.size(path) : 0;
    }

    public void rewrite(Store store) throws IOException {
        awaitBackgroundRewrite();
        if (rewriteBuffer != null) {
            finishBackgroundRewrite();
        }
        flush();
        Path temp = writeTemp(snapshot(store));
        pending.reset();
        replaceWith(temp);
    }

    public boolean rewriteInBackground(Store store) {
        if (isRewriting() || rewriteBuffer != null) {
            return false;
        }
        List<List<String>> snapshot = snapshot(store);
        rewriteBuffer = new ByteArrayOutputStream();
        backgroundRewrite = CompletableFuture.runAsync(() -> writeTempUnchecked(snapshot), writer)
                .whenComplete((done, failure) -> {
                    if (failure != null) {
                        System.err.println("Background AOF rewrite failed: " + failure.getMessage());
                    } else {
                        System.out.println("Background AOF rewrite wrote " + snapshot.size() + " commands");
                    }
                });
        return true;
    }

    public boolean isRewriting() {
        return !backgroundRewrite.isDone();
    }

    public void awaitBackgroundRewrite() {
        try {
            backgroundRewrite.join();
        } catch (CompletionException ignored) {
        }
    }

    private void finishBackgroundRewrite() throws IOException {
        byte[] writtenMeanwhile = rewriteBuffer.toByteArray();
        rewriteBuffer = null;
        if (backgroundRewrite.isCompletedExceptionally()) {
            return;
        }
        Path temp = tempPath();
        try (FileChannel tempChannel = FileChannel.open(temp, WRITE, APPEND)) {
            writeFully(tempChannel, writtenMeanwhile);
            tempChannel.force(true);
        }
        flush();
        pending.reset();
        replaceWith(temp);
        System.out.println("Background AOF rewrite finished (+" + writtenMeanwhile.length + " bytes written meanwhile)");
    }

    private void replaceWith(Path temp) throws IOException {
        fsyncInFlight.join();
        if (channel != null) {
            channel.close();
            channel = null;
        }
        Files.move(temp, path, REPLACE_EXISTING, ATOMIC_MOVE);
        sizeAfterLastRewrite = size();
        unsyncedWrites = false;
    }

    private FileChannel openChannel() throws IOException {
        if (channel == null) {
            channel = FileChannel.open(path, CREATE, WRITE, APPEND);
        }
        return channel;
    }

    public void truncate(long validBytes) throws IOException {
        try (FileChannel file = FileChannel.open(path, WRITE)) {
            file.truncate(validBytes);
            file.force(true);
        }
        sizeAfterLastRewrite = validBytes;
    }

    public void markLoaded() throws IOException {
        sizeAfterLastRewrite = size();
    }

    private static List<List<String>> snapshot(Store store) {
        List<List<String>> commands = new ArrayList<>();
        store.forEachLive((key, object) -> commands.addAll(rebuildCommands(key, object)));
        return commands;
    }

    private void writeTempUnchecked(List<List<String>> commands) {
        try {
            writeTemp(commands);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path tempPath() {
        return path.resolveSibling(path.getFileName() + ".tmp");
    }

    private Path writeTemp(List<List<String>> commands) throws IOException {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        for (List<String> command : commands) {
            encoded.writeBytes(Resp.encodeArray(command));
        }
        Path temp = tempPath();
        try (FileChannel tempChannel = FileChannel.open(temp, CREATE, WRITE, TRUNCATE_EXISTING)) {
            writeFully(tempChannel, encoded.toByteArray());
            tempChannel.force(true);
        }
        return temp;
    }

    private static void writeFully(FileChannel target, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            target.write(buffer);
        }
    }

    private static void forceUnchecked(FileChannel target) {
        try {
            target.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public byte[] read() throws IOException {
        return Files.exists(path) ? Files.readAllBytes(path) : new byte[0];
    }

    private static List<List<String>> rebuildCommands(String key, RedisObject object) {
        if (object.isString()) {
            return List.of(setCommand(key, object));
        }
        if (object.isBloom()) {
            List<String> load = List.of("BF.LOADCHUNK", key, "1", object.bloom().dump());
            return object.hasExpiry()
                    ? List.of(load, List.of("PEXPIREAT", key, Long.toString(object.expiresAtMillis())))
                    : List.of(load);
        }
        List<String> add = new ArrayList<>();
        add.add(key);
        if (object.isList()) {
            add.add(0, "RPUSH");
            add.addAll(object.list().values());
        } else if (object.isSet()) {
            add.add(0, "SADD");
            add.addAll(object.set().members());
        } else if (object.isHash()) {
            add.add(0, "HSET");
            for (Map.Entry<String, String> entry : object.hash().entries()) {
                add.add(entry.getKey());
                add.add(entry.getValue());
            }
        } else {
            add.add(0, "ZADD");
            for (Skiplist.Entry entry : object.sortedSet().entries()) {
                add.add(Scores.format(entry.score()));
                add.add(entry.member());
            }
        }
        if (!object.hasExpiry()) {
            return List.of(add);
        }
        return List.of(add, List.of("PEXPIREAT", key, Long.toString(object.expiresAtMillis())));
    }

    private static List<String> setCommand(String key, RedisObject object) {
        if (!object.hasExpiry()) {
            return List.of("SET", key, object.value());
        }
        return List.of("SET", key, object.value(), "PXAT", Long.toString(object.expiresAtMillis()));
    }
}
