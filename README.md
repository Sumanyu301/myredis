<h1 align="center">🧱 myredis</h1>

<p align="center">
  <b>A Redis-compatible server, built from scratch in Java to learn how Redis really works.</b><br/>
  It speaks RESP, so the real <code>redis-cli</code> can't tell the difference.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white" alt="Java 21" />
  <img src="https://img.shields.io/badge/dependencies-zero-brightgreen?style=for-the-badge" alt="Zero dependencies" />
  <img src="https://img.shields.io/badge/protocol-RESP2-DD0031?style=for-the-badge&logo=redis&logoColor=white" alt="RESP2" />
  <img src="https://img.shields.io/badge/threads-one-blueviolet?style=for-the-badge" alt="Single-threaded" />
</p>

---

## ⚡ Quick start

**You need:** Java 21+ and Maven 3.9+. For poking at it, `redis-cli` too (`brew install redis` / `apt install redis-tools`).

```bash
git clone https://github.com/Sumanyu301/myredis.git && cd myredis
mvn -q package -DskipTests          # builds target/myredis.jar
java -jar target/myredis.jar        # listens on port 7379, writes myredis.aof
```

```bash
$ redis-cli -p 7379
127.0.0.1:7379> SET greeting hello EX 60
OK
127.0.0.1:7379> GET greeting
"hello"
127.0.0.1:7379> OBJECT ENCODING greeting
"embstr"
127.0.0.1:7379> PFADD visitors ann bob cat
(integer) 1
127.0.0.1:7379> PFCOUNT visitors
(integer) 3
```

Port **7379**, so it never clashes with a real Redis on 6379. Any Redis client library works too: point it at `localhost:7379`.

### Options

```bash
java -jar target/myredis.jar --port 7379 --maxkeys 100000 --maxmemory-policy allkeys-lfu --appendfsync everysec --aof data/myredis.aof
```

| Flag | Default | What it does |
| --- | --- | --- |
| `--port` | `7379` | TCP port |
| `--bind` | `0.0.0.0` | Address to listen on |
| `--maxkeys` | `0` (no limit) | Start evicting once the store holds this many keys |
| `--maxmemory-policy` | `allkeys-lru` | `allkeys-lru`, `allkeys-lfu` or `allkeys-random` |
| `--appendfsync` | `everysec` | `always` (safest), `everysec`, or `no` (fastest) |
| `--aof` | `myredis.aof` | Where the append-only file lives; it's replayed on start |

`CONFIG SET maxmemory-policy …` and `CONFIG SET appendfsync …` also switch these live. Stop with Ctrl+C: it flushes and fsyncs the AOF first. Even `kill -9` loses no acknowledged write.

## 📊 How it compares to real Redis

Measured with Redis's own `redis-benchmark` against Redis 8.6.2, both with the AOF on (`appendfsync everysec`), 50 clients, Apple M4 Pro:

| | Redis 8.6 | myredis |
| --- | --- | --- |
| `GET`, one command per round trip | 142k ops/s | **146k ops/s (103%)** |
| `SET`, one command per round trip | 170k ops/s | 99k ops/s (58%) |
| `GET`, 16 commands per round trip | 2.17M ops/s | 1.12M ops/s (51%) |
| Commands | 275 | 73 + 9 bloom filter commands |

**Differential-fuzzed against Redis 8.6:** 1.4 million random commands (`scripts/fuzz.sh`) across 57 command types, every reply byte-identical, even float formatting and HyperLogLog bytes. See [how the fuzzer works](docs/benchmarks-and-compatibility.md#differential-fuzzing-against-real-redis) and the 12 bugs it found.

Full tables (p50 / p99 latency for every command), where the gap comes from, memory, and a group-by-group compatibility map: **[docs/benchmarks-and-compatibility.md](docs/benchmarks-and-compatibility.md)**. Reproduce it with `scripts/benchmark.sh`.

## 🧠 What's inside

| Feature | How it works |
| --- | --- |
| **RESP protocol** | A hand-written encoder and decoder, binary-safe and pipelining-aware |
| **Event loop** | One thread serves every client through `java.nio.Selector` (kqueue on macOS, epoll on Linux), just like Redis |
| **Expiry** | Passive (checked on read) plus active: 20 random keys sampled every 100 ms, Redis's `activeExpireCycle` |
| **Eviction** | `allkeys-random`, **approximated LRU** (a 24-bit clock per key, sampling 5 keys into a 16-slot eviction pool) and **LFU** (a Morris log counter with decay in the same 24 bits), switchable with `CONFIG SET maxmemory-policy` |
| **Persistence** | An **incremental AOF**: every write reaches the file before its reply, fsynced once a second on a background thread (`appendfsync always / everysec / no`). Survives `kill -9`. A torn last command or an unfinished `MULTI` is truncated on load. `BGREWRITEAOF` (and auto-rewrite at 64 MB × 2) compacts it on a background thread, with a rewrite buffer so writes made meanwhile aren't lost |
| **Lists** | A byte-for-byte Redis **listpack** for small lists (one packed array, numbers stored as compact ints). Past 8 KB it becomes a **quicklist**, a linked list of listpacks |
| **Sets** | A byte-level Redis **intset** for small sets of integers (sorted, binary-searched, widens from 2 to 4 to 8 bytes on demand), a listpack for small mixed sets, then a hashtable |
| **Sorted sets** | A listpack while small, then a **skiplist** (with spans, for O(log n) rank) plus a hash map for O(1) scores, the same structure as Redis |
| **Geospatial** | `GEOADD` stores a 52-bit **geohash** as a sorted set score. `GEOSEARCH` scans the 9 surrounding cells and filters by haversine distance. Scores, distances and hashes match Redis's docs exactly |
| **Hashes** | A listpack while small, then our own hash table with Redis-style **incremental rehashing**: a resize moves one bucket per command, so it never pauses the server |
| **String growth** | `APPEND` turns an embstr into a growable **SDS** buffer that doubles its spare room (then grows +1 MB at a time). `DEBUG SDSLEN` shows it live |
| **Pub/Sub** | `SUBSCRIBE` / `PSUBSCRIBE` / `PUBLISH`, with replies byte-identical to Redis. Each client has an output queue, and the loop writes only when a socket can take it (`OP_WRITE`), so a stalled subscriber never blocks anyone. Past 32 MB behind, it's disconnected, like Redis's `client-output-buffer-limit pubsub` |
| **Bloom filters** | `BF.ADD` / `BF.EXISTS` and friends: scalable layers (2× capacity, ½ error each), double hashing with MurmurHash64A. Measured 0 false negatives and 0.96% false positives at a 1% target, 1.14 MB for 1M items |
| **HyperLogLog** | Count unique items in 12 KB with ~0.81% error. Sparse then dense encoding, MurmurHash64A and the Ertl estimator: **byte-for-byte identical to real Redis 8.6** |
| **Object encodings** | `int` / `embstr` / `raw` for strings, `listpack` / `quicklist` for lists, `intset` / `listpack` / `hashtable` for sets, `listpack` / `skiplist` for sorted sets, `listpack` / `hashtable` for hashes, decided the way Redis does |
| **Transactions** | `MULTI` / `EXEC` / `DISCARD` with a per-connection queue. Queuing mistakes abort with `EXECABORT`, and there's no rollback, just like Redis. **`WATCH`** adds optimistic locking: `EXEC` returns nil if a watched key changed (replies verified identical to Redis) |
| **Keyspace** | `TYPE`, `EXISTS`, and `KEYS` with a port of Redis's glob matcher (41/41 tricky patterns identical to Redis) |
| **Graceful shutdown** | Ctrl+C or SIGTERM: finish the current command, flush and fsync the AOF, close clients, exit |
| **Monitoring** | `INFO` keyspace stats, scraped by `redis_exporter` into Prometheus and graphed in Grafana |

## 📜 Commands

`PING` · `ECHO` · `SET` (with `EX`, `PXAT`) · `GET` · `DEL` · `EXPIRE` · `TTL` · `INCR` · `APPEND` · `STRLEN` · `GETRANGE` · `LPUSH` · `RPUSH` · `LPOP` · `RPOP` · `LLEN` · `LRANGE` · `SADD` · `SREM` · `SISMEMBER` · `SMEMBERS` · `SCARD` · `SINTER` · `SUNION` · `SDIFF` · `ZADD` · `ZINCRBY` · `ZREM` · `ZSCORE` · `ZCARD` · `ZRANK` · `ZRANGE` · `ZRANGEBYSCORE` · `GEOADD` · `GEOPOS` · `GEODIST` · `GEOHASH` · `GEOSEARCH` · `HSET` · `HGET` · `HDEL` · `HEXISTS` · `HLEN` · `HGETALL` · `HKEYS` · `HVALS` · `HINCRBY` · `PFADD` · `PFCOUNT` · `PFMERGE` · `PFDEBUG ENCODING` · `BF.RESERVE` · `BF.ADD` · `BF.MADD` · `BF.EXISTS` · `BF.MEXISTS` · `BF.CARD` · `BF.INFO` · `BF.SCANDUMP` · `BF.LOADCHUNK` · `TYPE` · `EXISTS` · `KEYS` · `PEXPIREAT` · `INFO` · `OBJECT ENCODING` · `OBJECT FREQ` · `CONFIG GET/SET maxmemory-policy / appendfsync` · `OBJECT IDLETIME` · `MULTI` · `EXEC` · `DISCARD` · `WATCH` · `UNWATCH` · `SUBSCRIBE` · `UNSUBSCRIBE` · `PSUBSCRIBE` · `PUNSUBSCRIBE` · `PUBLISH` · `PUBSUB CHANNELS/NUMSUB/NUMPAT` · `BGREWRITEAOF` · `DEBUG SLEEP` / `SDSLEN` · `CLIENT` / `LATENCY` (stubs for monitoring tools)

## 🏗️ How it fits together

```
 redis-cli ──TCP──▶ AsyncTcpServer ──▶ QueryBuffer ──▶ Resp.decode ──▶ Eval ──▶ Store
                    (one thread,       (per client,     (RESP →         │        ├─ HashMap<String, RedisObject>
                     NIO Selector)      pipelining)      commands)      │        ├─ RandomKeySet (O(1) random key)
                                                                        │        └─ EvictionPool (LRU candidates)
                                                                        └─▶ Aof (append before reply, fsync, rewrite, replay)
```

```
src/main/java/com/myredis
├── server/   event loop, per-client buffers, request handling
├── core/     RESP, commands, store, expiry, eviction, AOF, encodings
├── config/   command-line options and defaults
└── storm/    load generator for the monitoring demo
```

## 📈 Watch eviction live

```bash
java -jar target/myredis.jar --maxkeys 100
monitoring/run.sh                                  # redis_exporter + Prometheus + Grafana
java -cp target/classes com.myredis.storm.StormSet # 5 clients firing random SETs
```

Open <http://localhost:3000/d/myredis> and watch the key count climb to the limit of 100, then drop as eviction kicks in: a perfect sawtooth.

## 🧪 Tests

```bash
mvn test
```

251 tests. Time and randomness are injected (`InstantSource`, `RandomGenerator`), so expiry, eviction and fsync timing are tested deterministically, without any `sleep()`. Several suites use vectors taken from real Redis 8.6 (HyperLogLog bytes, geohash scores, `KEYS` glob results).

```bash
scripts/fuzz.sh                      # 10 seeds x 20,000 random commands against a real redis-server
SEEDS=50 scripts/fuzz.sh             # the full 1.4M-command run
```

## 📚 The write-up

Every step, every "why", and every question asked along the way is in **[docs/build-your-own-redis-in-java.md](docs/build-your-own-redis-in-java.md)**. 33 lessons, from RESP down to why an `embstr` is 44 bytes, how a HyperLogLog counts a million users in 12 KB, and why `write()` and `fsync()` are different promises.

## 🙏 Credits

The early design draws on ideas from [DiceDB](https://github.com/DiceDB/dice) by Arpit Bhayani, and from Redis itself. Where they differ, myredis usually sides with real Redis, and the write-up explains each choice. From here on, it heads in its own direction.
