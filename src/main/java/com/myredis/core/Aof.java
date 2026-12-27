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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

public final class Aof {

    private final Path path;
    private final Executor writer;
    private CompletableFuture<Void> backgroundRewrite = CompletableFuture.completedFuture(null);

    public Aof(Path path) {
        this(path, Executors.newSingleThreadExecutor(Thread.ofPlatform().name("aof-rewriter").daemon(true).factory()));
    }

    public Aof(Path path, Executor writer) {
        this.path = path;
        this.writer = writer;
    }

    public void rewrite(Store store) throws IOException {
        write(snapshot(store));
    }

    public boolean rewriteInBackground(Store store) {
        if (isRewriting()) {
            return false;
        }
        List<List<String>> snapshot = snapshot(store);
        backgroundRewrite = CompletableFuture.runAsync(() -> writeUnchecked(snapshot), writer)
                .whenComplete((done, failure) -> {
                    if (failure != null) {
                        System.err.println("Background AOF rewrite failed: " + failure.getMessage());
                    } else {
                        System.out.println("Background AOF rewrite finished (" + snapshot.size() + " commands)");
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

    private static List<List<String>> snapshot(Store store) {
        List<List<String>> commands = new ArrayList<>();
        store.forEachLive((key, object) -> commands.addAll(rebuildCommands(key, object)));
        return commands;
    }

    private void writeUnchecked(List<List<String>> commands) {
        try {
            write(commands);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void write(List<List<String>> commands) throws IOException {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        for (List<String> command : commands) {
            encoded.writeBytes(Resp.encodeArray(command));
        }
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temp, CREATE, WRITE, TRUNCATE_EXISTING)) {
            ByteBuffer bytes = ByteBuffer.wrap(encoded.toByteArray());
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        Files.move(temp, path, REPLACE_EXISTING, ATOMIC_MOVE);
    }

    public byte[] read() throws IOException {
        return Files.exists(path) ? Files.readAllBytes(path) : new byte[0];
    }

    private static List<List<String>> rebuildCommands(String key, RedisObject object) {
        if (!object.isList()) {
            return List.of(setCommand(key, object));
        }
        List<String> push = new ArrayList<>();
        push.add("RPUSH");
        push.add(key);
        push.addAll(object.list().values());
        if (!object.hasExpiry()) {
            return List.of(push);
        }
        return List.of(push, List.of("PEXPIREAT", key, Long.toString(object.expiresAtMillis())));
    }

    private static List<String> setCommand(String key, RedisObject object) {
        if (!object.hasExpiry()) {
            return List.of("SET", key, object.value());
        }
        return List.of("SET", key, object.value(), "PXAT", Long.toString(object.expiresAtMillis()));
    }
}
