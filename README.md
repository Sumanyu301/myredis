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

```bash
mvn -q package -DskipTests
java -cp target/classes com.myredis.Main      # listens on port 7379
```

```bash
$ redis-cli -p 7379
127.0.0.1:7379> SET greeting hello EX 60
OK
127.0.0.1:7379> GET greeting
"hello"
127.0.0.1:7379> OBJECT ENCODING greeting
"embstr"
127.0.0.1:7379> INCR visits
(integer) 1
```

Port **7379**, so it never clashes with a real Redis on 6379.

## 🧠 What's inside

| Feature | How it works |
| --- | --- |
| **RESP protocol** | A hand-written encoder and decoder, binary-safe and pipelining-aware |
| **Event loop** | One thread serves every client through `java.nio.Selector` (kqueue on macOS, epoll on Linux), just like Redis |
| **Expiry** | Passive (checked on read) plus active: 20 random keys sampled every 100 ms, Redis's `activeExpireCycle` |
| **Eviction** | `allkeys-random` and **approximated LRU**: a 24-bit clock per key, sampling 5 keys into a 16-slot eviction pool |
| **Persistence** | AOF rewrite (`BGREWRITEAOF`): a point-in-time snapshot is taken on the event loop, then written, fsynced and atomically renamed **on a background thread**, and replayed on startup |
| **Lists** | A byte-for-byte Redis **listpack** for small lists (one packed array, numbers stored as compact ints). Past 8 KB it becomes a **quicklist**, a linked list of listpacks |
| **Object encodings** | `int` / `embstr` / `raw` for strings, `listpack` / `quicklist` for lists, decided the way Redis does |
| **Transactions** | `MULTI` / `EXEC` / `DISCARD` with a per-connection queue. Queuing mistakes abort with `EXECABORT`, and there's no rollback, just like Redis |
| **Graceful shutdown** | Ctrl+C or SIGTERM: finish the current command, save to the AOF, close clients, exit |
| **Monitoring** | `INFO` keyspace stats, scraped by `redis_exporter` into Prometheus and graphed in Grafana |

## 📜 Commands

`PING` · `ECHO` · `SET` (with `EX`, `PXAT`) · `GET` · `DEL` · `EXPIRE` · `TTL` · `INCR` · `LPUSH` · `RPUSH` · `LPOP` · `RPOP` · `LLEN` · `LRANGE` · `PEXPIREAT` · `INFO` · `OBJECT ENCODING` · `OBJECT IDLETIME` · `MULTI` · `EXEC` · `DISCARD` · `BGREWRITEAOF` · `DEBUG SLEEP` · `CLIENT` / `LATENCY` (stubs for monitoring tools)

## 🏗️ How it fits together

```
 redis-cli ──TCP──▶ AsyncTcpServer ──▶ QueryBuffer ──▶ Resp.decode ──▶ Eval ──▶ Store
                    (one thread,       (per client,     (RESP →         │        ├─ HashMap<String, RedisObject>
                     NIO Selector)      pipelining)      commands)      │        ├─ RandomKeySet (O(1) random key)
                                                                        │        └─ EvictionPool (LRU candidates)
                                                                        └─▶ Aof (rewrite + replay)
```

```
src/main/java/com/myredis
├── server/   event loop, per-client buffers, request handling
├── core/     RESP, commands, store, expiry, eviction, AOF, encodings
├── config/   port, key limit, eviction policy
└── storm/    load generator for the monitoring demo
```

## 📈 Watch eviction live

```bash
java -cp target/classes com.myredis.Main
monitoring/run.sh                                  # redis_exporter + Prometheus + Grafana
java -cp target/classes com.myredis.storm.StormSet # 5 clients firing random SETs
```

Open <http://localhost:3000/d/myredis> and watch the key count climb to the limit of 100, then drop as eviction kicks in: a perfect sawtooth.

## 🧪 Tests

```bash
mvn test
```

Time and randomness are injected (`InstantSource`, `RandomGenerator`), so expiry and eviction are tested deterministically, without any `sleep()`.

## 📚 The write-up

Every step, every "why", and every question asked along the way is in **[docs/build-your-own-redis-in-java.md](docs/build-your-own-redis-in-java.md)**. It starts from RESP and goes all the way down to why an `embstr` is 44 bytes and how the JVM lays out our objects.

## 🙏 Credits

The early design draws on ideas from [DiceDB](https://github.com/DiceDB/dice) by Arpit Bhayani, and from Redis itself. Where they differ, myredis usually sides with real Redis, and the write-up explains each choice. From here on, it heads in its own direction.
