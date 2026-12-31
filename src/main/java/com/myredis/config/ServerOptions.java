package com.myredis.config;

import com.myredis.core.Aof;
import com.myredis.core.EvictionPolicy;

import java.nio.file.Path;
import java.util.Locale;

public record ServerOptions(String host, int port, int keysLimit, EvictionPolicy evictionPolicy,
                            Path aofFile, Aof.FsyncPolicy fsyncPolicy) {

    public static final String USAGE = """
            Usage: java -jar myredis.jar [options]

              --port <n>                  TCP port (default 7379)
              --bind <host>               Address to listen on (default 0.0.0.0)
              --maxkeys <n>               Evict when the store holds n keys; 0 = no limit (default 0)
              --maxmemory-policy <name>   allkeys-lru | allkeys-lfu | allkeys-random (default allkeys-lru)
              --appendfsync <when>        always | everysec | no (default everysec)
              --aof <file>                Append-only file path (default myredis.aof)
              --help                      Show this message
            """;

    public static ServerOptions defaults() {
        return new ServerOptions(Config.HOST, Config.PORT, 0, Config.EVICTION_POLICY,
                Path.of(Config.AOF_FILE), Aof.FsyncPolicy.EVERYSEC);
    }

    public static ServerOptions parse(String[] args) {
        ServerOptions options = defaults();
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (flag.equals("--help") || flag.equals("-h")) {
                throw new IllegalArgumentException(USAGE);
            }
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("Missing value for " + flag + "\n\n" + USAGE);
            }
            String value = args[++i];
            options = switch (flag) {
                case "--port" -> options.withPort(parseInt(flag, value, 1, 65535));
                case "--bind" -> new ServerOptions(value, options.port, options.keysLimit, options.evictionPolicy, options.aofFile, options.fsyncPolicy);
                case "--maxkeys" -> new ServerOptions(options.host, options.port, parseInt(flag, value, 0, Integer.MAX_VALUE), options.evictionPolicy, options.aofFile, options.fsyncPolicy);
                case "--maxmemory-policy" -> new ServerOptions(options.host, options.port, options.keysLimit, policy(value), options.aofFile, options.fsyncPolicy);
                case "--appendfsync" -> new ServerOptions(options.host, options.port, options.keysLimit, options.evictionPolicy, options.aofFile, fsync(value));
                case "--aof" -> new ServerOptions(options.host, options.port, options.keysLimit, options.evictionPolicy, Path.of(value), options.fsyncPolicy);
                default -> throw new IllegalArgumentException("Unknown option " + flag + "\n\n" + USAGE);
            };
        }
        return options;
    }

    public int effectiveKeysLimit() {
        return keysLimit == 0 ? Integer.MAX_VALUE : keysLimit;
    }

    private ServerOptions withPort(int newPort) {
        return new ServerOptions(host, newPort, keysLimit, evictionPolicy, aofFile, fsyncPolicy);
    }

    private static int parseInt(String flag, String value, int min, int max) {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= min && parsed <= max) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(flag + " needs a number from " + min + " to " + max + ", got '" + value + "'");
    }

    private static EvictionPolicy policy(String value) {
        EvictionPolicy policy = EvictionPolicy.fromConfigName(value);
        if (policy == null) {
            throw new IllegalArgumentException("--maxmemory-policy must be allkeys-lru, allkeys-lfu or allkeys-random, got '" + value + "'");
        }
        return policy;
    }

    private static Aof.FsyncPolicy fsync(String value) {
        try {
            return Aof.FsyncPolicy.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--appendfsync must be always, everysec or no, got '" + value + "'");
        }
    }
}
