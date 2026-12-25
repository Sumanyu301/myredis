package com.myredis.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

public final class Aof {

    private final Path path;

    public Aof(Path path) {
        this.path = path;
    }

    public void rewrite(Store store) throws IOException {
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        store.forEachLive((key, object) -> {
            for (List<String> command : rebuildCommands(key, object)) {
                commands.writeBytes(Resp.encodeArray(command));
            }
        });

        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temp, CREATE, WRITE, TRUNCATE_EXISTING)) {
            ByteBuffer bytes = ByteBuffer.wrap(commands.toByteArray());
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
