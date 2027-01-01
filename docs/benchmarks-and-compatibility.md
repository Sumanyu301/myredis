# myredis vs Redis: speed, memory and compatibility

How close is a from-scratch Java Redis to the real thing? This page measures it with Redis's own tool (`redis-benchmark`) and lists, group by group, what is and isn't implemented.

## TL;DR

| | Redis 8.6.2 | myredis |
| --- | --- | --- |
| Language | C | Java 21, zero dependencies |
| Reads (`GET`, no pipelining) | 142k ops/s | **146k ops/s (103%)** |
| Writes (`SET`, no pipelining) | 170k ops/s | 99k ops/s (58%) |
| Pipelined `GET` (16 per round trip) | 2.17M ops/s | 1.12M ops/s (51%) |
| Memory after the run | 14 MB RSS | ~500 MB RSS (mostly JVM heap reservation) |
| Commands | 275 | 73 of them, plus 9 `BF.*` bloom filter commands |
| Survives `kill -9` | Yes (AOF) | Yes (AOF, verified) |
| Byte-identical data | — | HyperLogLog bytes, listpack layout, geohash scores |

Reads match Redis without pipelining, writes run at half to three quarters of its speed, and memory is where a JVM pays the most.

## How it was measured

- **Machine:** Apple M4 Pro (14 cores), macOS, OpenJDK 21.0.11, Redis 8.6.2 (Homebrew).
- **Fair durability:** both servers write an AOF with `appendfsync everysec`. Redis: `--appendonly yes --save ""`. myredis always writes its AOF.
- **Load:** `redis-benchmark -n 300000 -c 50`, once without pipelining (`-P 1`) and once with 16 commands per round trip (`-P 16`). Client and servers are on the same machine.
- **JVM warmup:** myredis gets one untimed run first, so the JIT compiler has optimised the hot paths. A cold JVM is slower for its first few seconds.
- **Reproduce:** `scripts/benchmark.sh` (needs `redis-server`, `redis-benchmark`, Maven and Python 3).

Numbers move by ±10% between runs. The ratios are what matter.

## Throughput and latency

### Without pipelining: one command per round trip

Each client waits for its reply before sending the next command, so **network round trips dominate** and both servers look alike.

| Command | Redis ops/s | myredis ops/s | myredis / Redis | p50 ms (Redis / myredis) | p99 ms (Redis / myredis) |
| --- | --- | --- | --- | --- | --- |
| PING | 148,957 | 146,199 | **98%** | 0.22 / 0.26 | 0.44 / 0.56 |
| GET | 142,383 | 146,413 | **103%** | 0.23 / 0.26 | 0.45 / 0.57 |
| SET | 169,779 | 99,010 | 58% | 0.14 / 0.47 | 0.46 / 0.97 |
| INCR | 161,204 | 111,899 | 69% | 0.15 / 0.41 | 0.46 / 0.86 |
| LPUSH | 172,911 | 88,652 | 51% | 0.14 / 0.54 | 0.43 / 1.08 |
| RPUSH | 167,224 | 89,740 | 54% | 0.14 / 0.53 | 0.45 / 1.08 |
| LPOP | 170,746 | 110,092 | 64% | 0.14 / 0.42 | 0.45 / 0.87 |
| RPOP | 170,940 | 110,783 | 65% | 0.14 / 0.42 | 0.45 / 0.87 |
| SADD | 154,321 | 112,613 | 73% | 0.22 / 0.41 | 0.45 / 0.83 |
| HSET | 169,683 | 90,525 | 53% | 0.14 / 0.52 | 0.44 / 1.05 |
| ZADD | 155,844 | 108,186 | 69% | 0.21 / 0.42 | 0.46 / 0.89 |
| LRANGE 0 99 | 108,382 | 74,553 | 69% | 0.24 / 0.62 | 0.33 / 1.27 |

### With pipelining: 16 commands per round trip

Pipelining removes most of the network cost, so this measures **the server itself**: parsing, executing, logging, replying.

| Command | Redis ops/s | myredis ops/s | myredis / Redis |
| --- | --- | --- | --- |
| PING | 2,542,373 | 1,807,229 | 71% |
| GET | 2,173,913 | 1,115,242 | 51% |
| SET | 1,190,476 | 498,339 | 42% |
| INCR | 1,351,351 | 694,444 | 51% |
| LPUSH | 1,162,791 | 330,761 | 28% |
| RPUSH | 1,176,471 | 339,366 | 29% |
| LPOP | 1,181,102 | 980,392 | 83% |
| RPOP | 1,315,790 | 1,041,667 | 79% |
| SADD | 1,986,755 | 700,935 | 35% |
| HSET | 1,111,111 | 323,625 | 29% |
| ZADD | 1,612,903 | 619,835 | 38% |
| LRANGE 0 99 | 269,542 | 97,847 | 36% |

### Where the gap comes from

We haven't profiled with a sampling profiler yet, so these are the likely contributors, read off the code and the pattern in the tables:

```
one write, myredis                                one write, Redis
──────────────                                    ─────────────
bytes → Java String (ISO-8859-1 copy)             bytes stay bytes (sds)
→ List<String> args                               → robj argv[] (often shared)
→ execute                                         → execute
→ AOF: List<String> → RESP bytes → buffer copy    → AOF: append argv to one sds buffer
→ reply byte[] → ByteBuffer → socket              → reply into a per-client buffer
```

- **The event loop isn't the bottleneck.** `PING` does almost nothing but read, parse and reply, and it reaches 98% unpipelined and 71% pipelined. So the NIO Selector loop is nearly as fast as Redis's `ae` loop.
- **Writes that log more bytes fall further behind.** `LPOP`/`RPOP` log two short words and stay at about 80% pipelined. `LPUSH`, `HSET` and `SADD` log their whole payload and drop to about 30%. Every logged write is re-encoded into RESP and copied into the AOF buffer, while Redis appends `argv` straight into one growing `sds`.
- **Every command allocates.** `GET` doesn't log anything, yet it drops from 103% to 51% once pipelining takes the network out of the picture. Each argument becomes a `java.lang.String` and each reply a fresh `byte[]`. That's millions of short-lived objects per second for the GC.
- **Next step:** profile with JFR (`java -XX:+FlightRecorder`) or async-profiler before optimising anything.

### A bug the benchmark found

The first run "hung" on `LRANGE_100`. It was actually running at **712 ops/s with 70 ms per call**, because `LRANGE 0 99` decoded the *whole* 600,000-item quicklist and then took the first 100. The fix walks the quicklist's nodes, skips whole nodes by their counts and decodes only the ones that overlap the range, like Redis. Afterwards: **74,553 ops/s, 100× faster**. That's why you benchmark.

### Memory

| | Redis | myredis |
| --- | --- | --- |
| Process RSS after the run | 14 MB | ~500 MB |
| Why | `used_memory` 4 MB of data plus the allocator | The JVM reserves heap up front, then grows; RSS ≠ live data |

Run myredis with a heap cap (`java -Xmx256m -jar target/myredis.jar`) to bound it. Redis also gets value from tricks we copied (listpacks, intsets, embstr), but per object the JVM still adds a 12–16 byte header plus pointer overhead. That's the honest cost of writing a database in a managed language.

## Compatibility: how far from Redis?

### Commands, by Redis's own groups (from `COMMAND DOCS` on Redis 8.6.2)

| Group | Implemented / Redis | What we have | Biggest missing |
| --- | --- | --- | --- |
| transactions | 5 / 5 | `MULTI` `EXEC` `DISCARD` `WATCH` `UNWATCH` | — |
| hyperloglog | 4 / 5 | `PFADD` `PFCOUNT` `PFMERGE` `PFDEBUG`, **byte-identical** | `PFSELFTEST` |
| geo | 5 / 10 | `GEOADD` `GEOPOS` `GEODIST` `GEOHASH` `GEOSEARCH` | `GEOSEARCHSTORE`, the old `GEORADIUS*` family |
| set | 8 / 17 | add, remove, membership, members, card, inter / union / diff | `SPOP`, `SRANDMEMBER`, `*STORE`, `SSCAN` |
| hash | 9 / 28 | set, get, delete, exists, len, getall, keys, vals, incrby | `HMGET`, `HSCAN`, hash-field TTLs (`HEXPIRE`…) |
| list | 6 / 22 | push, pop, len, range | `LINDEX`, `LSET`, `LREM`, blocking `BLPOP` / `BLMOVE` |
| generic | 8 / 29 | `DEL` `EXPIRE` `PEXPIREAT` `TTL` `TYPE` `EXISTS` `KEYS` `OBJECT` | `SCAN`, `RENAME`, `PERSIST`, `PTTL`, `DUMP`/`RESTORE` |
| sorted-set | 8 / 35 | add, incrby, rem, score, card, rank, range, rangebyscore | `ZREVRANGE`, `ZPOPMIN`, `ZUNIONSTORE`, `ZSCAN` |
| string | 6 / 25 | `SET` `GET` `INCR` `APPEND` `STRLEN` `GETRANGE` | `MSET`/`MGET`, `INCRBY`, `DECR`, `SETNX`, `GETEX` |
| connection | 3 / 8 | `PING` `ECHO` `CLIENT` (stub) | `HELLO` (RESP3), `AUTH`, `SELECT` |
| server | 5 / 31 | `INFO` `CONFIG GET/SET` (2 options) `BGREWRITEAOF` `DEBUG` `LATENCY` (stub) | `DBSIZE`, `FLUSHALL`, `SAVE`/`BGSAVE`, `SLOWLOG`, `ACL` |
| pubsub | 6 / 9 | `SUBSCRIBE` `UNSUBSCRIBE` `PSUBSCRIBE` `PUNSUBSCRIBE` `PUBLISH` `PUBSUB`, replies byte-identical | Sharded `SSUBSCRIBE` / `SPUBLISH` (cluster only) |
| **stream** | **0 / 19** | — | `XADD` `XREAD` consumer groups |
| **scripting** | **0 / 8** | — | `EVAL`, functions (Lua) |
| **bitmap** | **0 / 7** | — | `SETBIT` `BITCOUNT` `BITFIELD` |
| cluster / module | 0 / 17 | — | Sharding, modules API |
| **Total** | **73 / 275 (27%)** | plus 9 RedisBloom-style `BF.*` commands | |

27% of commands sounds small, but it covers the commands most applications use most of the time: strings, lists, sets, hashes, sorted sets, expiry, transactions, pub/sub.

### Beyond commands: the features that make Redis "Redis"

| Feature | Redis | myredis |
| --- | --- | --- |
| RESP2 protocol | ✅ | ✅ binary-safe, pipelining |
| RESP3 (`HELLO 3`) | ✅ | ❌ |
| Single-threaded event loop | ✅ `ae` (epoll / kqueue) | ✅ NIO Selector (epoll / kqueue) |
| I/O threads | ✅ optional | ❌ |
| Expiry (passive + active sampling) | ✅ | ✅ same algorithm |
| Eviction: random, approximated LRU, LFU | ✅ | ✅ same sampling, pool and counters |
| Memory limit in **bytes** (`maxmemory`) | ✅ | ❌ limit by key count (`--maxkeys`) |
| AOF: append, fsync policies, rewrite, torn-tail repair | ✅ | ✅ |
| AOF format | Multi-part (base + incr + manifest) | Single file + rewrite buffer (Redis ≤ 6 style) |
| RDB snapshots | ✅ | ❌ |
| Encodings: int / embstr / raw, listpack, quicklist, intset, skiplist, hashtable | ✅ | ✅ same thresholds |
| Incremental rehashing | ✅ | ✅ (hashes) |
| `MULTI` / `EXEC` / `WATCH` | ✅ | ✅ replies identical |
| Pub/Sub (channels + patterns) | ✅ | ✅ slow subscribers cut off at 32 MB, like Redis's `client-output-buffer-limit pubsub` |
| Blocking commands (`BLPOP`, `XREAD BLOCK`) | ✅ | ❌ |
| Keyspace notifications | ✅ | ❌ |
| Multiple databases (`SELECT`) | ✅ | ❌ one keyspace |
| Lua scripting / functions | ✅ | ❌ |
| Replication, Sentinel, Cluster | ✅ | ❌ |
| ACLs / `AUTH` / TLS | ✅ | ❌ |
| Probabilistic: HyperLogLog, Bloom | ✅ (Bloom via module) | ✅ |

## Differential fuzzing against real Redis

Matching Redis on the commands we tried by hand is one thing. `scripts/fuzz.sh` checks the ones nobody thought to try:

```
 seeded random generator ──► same command ──► Redis 8.6  ──► reply ─┐
  8 shared keys, every type,                                         ├─► equal?  no → log it with the last N commands,
  WRONGTYPE collisions, MULTI,                                        │           reset both, keep going
  bulk pushes across encoding  ──► same command ──► myredis ──► reply ─┘
  thresholds, bad arities
                           every 250 commands: TYPE, OBJECT ENCODING and the full contents of every key
```

- **Seeded:** a failure reproduces exactly with `--seed N`.
- **Normalised only where Redis itself is unordered:** `SMEMBERS`, `HGETALL`, `KEYS` and friends are sorted before comparing. A positive `TTL` is compared as "positive". Everything else must match byte for byte, including error text.
- **State checks** catch silent divergence: the same reply today, but different encodings or bytes underneath.

**Result: 50 seeds, 1,422,263 commands across 57 command types, 0 differences.**

### The 12 bugs it found

| # | Bug | Redis does |
| --- | --- | --- |
| 1 | `PFADD` on a set said "not a valid HyperLogLog string" | That error is only for *strings*; other types get the normal `WRONGTYPE` |
| 2 | An empty `PFADD` left the cached count marked fresh | Sets the stale bit (`0x80` in byte 15) even when nothing was added |
| 3 | A stale cached count was zeroed | Only sets the top bit; the old count stays in the other 7 bytes |
| 4 | A corrupt sparse HyperLogLog gave `WRONGTYPE` | Checks only the header up front; `INVALIDOBJ Corrupted HLL object detected` later |
| 5 | `ZSCORE` printed `1.0E-5` | `0.00001`: Redis's own `fpconv_dtoa` (Grisu2) rules, ported exactly, including the ~0.08% of doubles where Grisu2 prints one digit more than necessary |
| 6 | `GEOPOS` off in the 15th digit | clang fuses `min + x * scale` into one FMA instruction on Apple Silicon; we use `Math.fma` to match |
| 7 | A negative score decoded as a huge geohash | Converting a negative double to `uint64` gives 0 on ARM |
| 8 | Longitude exactly 180 was clamped | Redis lets the cell index overflow into the 53rd bit, and stores that score |
| 9 | `HINCRBY k f +5` accepted `+5` | `string2ll` rejects a leading `+` |
| 10 | Hashes converted at 128 fields | Redis 8 raised `hash-max-listpack-entries` to 512 |
| 11 | Lists became quicklists a few bytes early | Decides once per push, estimating with raw lengths; a quicklist node gets a fixed 8-byte margin per insert |
| 12 | `OBJECT ENCODING` with no key was queued inside `MULTI` | Each subcommand has its own arity, checked when queuing |

**Known, documented difference:** `APPEND` onto a HyperLogLog corrupts it. Redis edits sparse HyperLogLogs in place, so a later `PFADD` can still succeed on the damaged bytes. We decode, update and re-encode, so we reject it. The fuzzer skips this case and counts how often it would have happened.

**Platform note:** #6 and #7 match Redis **built for ARM64** (Homebrew on Apple Silicon). An x86-64 build doesn't fuse those operations, and converts negative doubles differently, so its last digit can differ there.

### What would close the gap fastest

1. **Blocking commands (`BLPOP`):** a client parks until a key gets data. Pub/Sub already gave us the hard part: per-client output queues, so the server can write to a client that didn't just ask.
2. **Streams:** the persistent cousin of Pub/Sub, where messages are kept and consumer groups track what each reader has seen.
3. **`SCAN` and the common missing commands** (`MGET`/`MSET`, `INCRBY`, `ZREVRANGE`, `HMGET`): mostly small, because the data structures already exist.
4. **Byte-based `maxmemory`:** estimate each object's size, and evict by bytes instead of key count.
5. **RDB snapshots:** a compact binary format to go with the AOF.
