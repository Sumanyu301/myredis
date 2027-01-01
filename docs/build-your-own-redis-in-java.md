# Build Your Own Redis in Java

Last updated: 2026-12-28

## Introduction

We are building a working Redis clone in plain Java 21, one small step at a time, until `redis-cli` can talk to it like a real Redis server. The code lives in `myredis`, and every lesson below matches one or two commits.

The route follows Arpit Bhayani's [DiceDB](https://github.com/DiceDB/dice) (the early `cleanup` branch), which was written in Go. We port each Go commit to Java, but we don't copy it line for line. Where Java works differently, or where the original leaves a TODO, we stop and explain the choice.

Each lesson has the same shape:

- **The idea:** what Redis does and why.
- **How we built it:** the classes and the key code.
- **Gotchas:** what broke and what we learned.

**You should know:** basic Java (records, switch expressions, collections), what a TCP socket is, and how to run `mvn test`. You'll also want `redis-cli` installed, because it's our client for every live test.

**Final shape so far:**

| Package | Classes | Job |
| --- | --- | --- |
| `config` | `Config` | Host, port 7379, key limit, AOF file name |
| `core` | `Resp`, `RedisCmd`, `Eval`, `Store`, `RedisObject`, `ExpiringKeys`, `Aof`, `TypeEncoding` | Protocol, commands, data and expiry |
| `server` | `SyncTcpServer`, `AsyncTcpServer`, `RequestHandler`, `QueryBuffer` | Networking, the event loop, pipelining |

## The big picture: the whole mental model on one page

Read this first. Every lesson below zooms into one box on this page.

### Redis in one sentence

**One thread runs a loop: wait for any socket to have data, parse the command, run it against an in-memory hash map, write the reply.** Everything else either keeps memory in check, keeps data safe on disk, or makes values smaller.

### The life of one command

```
redis-cli ──TCP──▶ NIO Selector (one thread waits on every socket)
                        │ "socket 7 has bytes"
                        ▼
                   QueryBuffer (per client: keeps half-received commands)
                        │ RESP bytes → ["SET","k","v"]
                        ▼
                   Transaction? ── inside MULTI → queue it, reply +QUEUED
                        │ no
                        ▼
                   Eval (the command switch) ──▶ Store (HashMap<String, RedisObject>)
                        │                           ├─ expiry: passive + active sampling
                        │                           └─ eviction: random, approximated LRU or LFU
                        ▼
                   RESP reply bytes ──▶ back to the same socket
```

### The eight big questions, and our answers

| Question | Our answer | Why this way | Lessons |
| --- | --- | --- | --- |
| **How do client and server talk?** | RESP: `*3\r\n$3\r\nSET…`, length-prefixed | Easy to parse, binary safe, and `redis-cli` already speaks it | 2, 3, 11 |
| **How does one server handle thousands of clients?** | One thread + an NIO `Selector` (epoll / kqueue underneath) | No locks, no context switches. Redis is limited by memory and network, not CPU | 4, 5, 10 |
| **Where does the data live?** | A `HashMap` of key → `RedisObject` (type, encoding, expiry, LRU clock, value) | O(1) lookups. The object header lets one key hold any type | 6, 13 |
| **How do keys expire?** | **Passive** (checked on read) + **active** (sample 20 keys with a TTL, repeat if over 25% were expired) | Exact expiry would need a timer per key. Sampling is cheap and good enough | 7, 8 |
| **What happens when memory is full?** | **Evict**: random, **approximated LRU** (sample 5 keys into a 16-slot pool, evict the idlest), or **LFU** (a log counter in the same 24 bits, evict the least used) | True LRU needs a linked list through every key. Sampling gets close for 3 bytes a key | 9, 14, 15, 26 |
| **How does data survive a restart?** | **AOF**: every write is appended **before its reply** and fsynced once a second (`appendfsync everysec`). A background rewrite compacts it (snapshot + a buffer of writes made meanwhile → temp file → atomic rename). A torn tail is truncated on load | Commands are the simplest format. `write()` survives a process crash, `fsync()` survives a power cut. Background means clients never freeze | 12, 19, 28 |
| **How do we stop without losing data?** | The shutdown hook only flags and wakes the loop. The loop finishes, waits for any background rewrite, flushes and fsyncs the AOF, closes clients | Only the loop thread may touch the store | 16 |
| **How do several commands run as one?** | `MULTI` queues, `EXEC` runs them back to back, with no rollback. `WATCH` cancels `EXEC` if a watched key changed (optimistic locking) | One thread means nothing can interleave inside `EXEC`; `WATCH` covers the gap between reading and `MULTI` | 17, 27 |

### How values are stored: small means packed, big means pointers

Every type has a **compact encoding** for small values and a **general one** for big values. Redis switches by itself, and `OBJECT ENCODING` shows which one a key uses.

| Type | Small | Switches when | Big | Lessons |
| --- | --- | --- | --- | --- |
| String | `int` (a number), `embstr` (≤ 44 bytes, one allocation with its header) | Not a number / longer than 44 bytes / first `APPEND` | `raw`: an SDS that doubles its spare room as it grows | 13, 24 |
| List | `listpack`: one byte array, no pointers | Over 8 KB (and back below 4 KB) | `quicklist`: a linked list of 8 KB listpacks | 18 |
| Set | `intset`: sorted numbers, binary search, 2/4/8 bytes each | A string arrives / over 512 numbers | `listpack` (≤ 128 members, each ≤ 64 bytes), then `hashtable` | 20 |
| Sorted set | `listpack`: member, score, member, score… sorted | Over 128 members / a member over 64 bytes | `skiplist` + hash map (O(log n) order, O(1) score) | 21 |
| Hash | `listpack`: field, value, field, value… | Over 512 fields / a field or value over 64 bytes | our own `Dict` with **incremental rehashing** | 23 |
| Geo | *not a type*: a sorted set whose score is a 52-bit geohash | — | — | 22 |
| HyperLogLog | *a string*: sparse run-length opcodes | Over 3,000 bytes / a register over 32 | dense: 16,384 × 6-bit registers = 12 KB | 25 |
| Bloom filter | *a module type* (`MBbloom--`): one bit array | The layer reaches its capacity | another layer: 2× the capacity, ½ the error | 30 |

**Why:** a pointer costs 8 bytes, and every separate heap block costs a header and a cache miss. For a few small values, a packed array you scan from start to end is both **smaller and faster** than a "proper" data structure. Once it grows, scanning gets slow, so it switches.

### The ideas that keep coming back

1. **One thread, so no locks.** Every command is atomic for free. The rule we never break: *nothing slow runs on the loop.* That's why the AOF rewrite moved to a background thread.
2. **Sample instead of being exact.** Active expiry, random eviction and approximated LRU all inspect a few random keys instead of everything. It's cheap, and close enough.
3. **Memory is the real limit.** Object headers (16 bytes in Redis, 32 in our Java version), embstr's 44-byte cut-off, listpack, intset: they all exist to save bytes. (See the memory deep dive.)
4. **Write safely: temp file, fsync, rename.** A crash leaves either the old file or the new one, never half of each.
5. **Behave like real Redis on the wire.** Same replies, same errors (`WRONGTYPE`, `EXECABORT`), same encodings and limits, so `redis-cli`, `redis_exporter` and Grafana just work.

### Code map

| Package | Class | Its job |
| --- | --- | --- |
| `config` | `ServerOptions` | Command-line flags (`--port`, `--maxkeys`, …) and their defaults |
| `server` | `AsyncTcpServer` | The event loop: Selector, accept, read, write, shutdown |
| | `Connection`, `QueryBuffer` | Per-client state: unread bytes, the open transaction, the output queue |
| | `RequestHandler` | Bytes in → commands → replies out; AOF replay and save |
| `core` | `Resp` | Encode and decode RESP |
| | `Eval`, `CommandTable` | What each command does; arity and READ/WRITE flags; the after-write hook (WATCH + AOF) |
| | `Glob` | Redis's `stringmatchlen`, for `KEYS` |
| | `Store`, `RedisObject`, `TypeEncoding` | The keyspace, the per-key header, type and encoding bits |
| | `LruClock`, `Lfu`, `EvictionPool`, `RandomKeySet` | Approximated LRU, LFU counters and random sampling |
| | `Aof` | Append buffer, fsync policy, background + auto rewrite with a rewrite buffer |
| | `Transaction` | The MULTI queue, watched keys and the dirty flag |
| | `PubSub`, `Subscriber` | Channel and pattern indexes; one client's subscriptions and where its messages go |
| | `Listpack`, `Quicklist`, `RedisList` | Lists |
| | `Intset`, `RedisSet` | Sets |
| | `Skiplist`, `RedisSortedSet`, `ScoreRange`, `Scores` | Sorted sets |
| | `Geohash`, `Geo` | Geohash encoding, haversine distance, 9-cell search |
| | `Dict`, `RedisHash` | Hash table with incremental rehashing; hashes |
| | `Sds` | A growable string buffer with greedy preallocation |
| | `HyperLogLog` | MurmurHash64A, sparse/dense registers, Ertl estimator |
| | `BloomFilter` | Scalable layers, double hashing, dump/load |
| | `Fpconv` | Redis's Grisu2 double printer, for scores and coordinates |
| `storm` | `StormSet` | A load generator for the Grafana demo |
| `fuzz` | `DifferentialFuzzer`, `CommandGenerator`, `RespClient` | Sends the same random commands to Redis and myredis and compares every reply |

### Where we are

DiceDB's original series is finished (Lessons 1–17 and 19). Lists, sets, sorted sets, geo, hashes, string growth, HyperLogLog, LFU, `WATCH`, incremental AOF, keyspace commands and bloom filters (18, 20–30), a benchmark against real Redis (31), Pub/Sub (32) and a differential fuzzer (33) are our own steps, built straight from Redis and RedisBloom. **The roadmap is complete.** See **Coming next** at the end for optional extras.

## Lesson 1: Project setup

A plain Maven project on Java 21 with JUnit 5 for tests. There are no runtime dependencies at all: networking, collections and files all come from the JDK.

- **Java 21** gives us records (`RedisObject`), switch expressions (the command dispatcher), and `InstantSource` for clocks we can fake in tests.
- **JUnit 5.11** runs every lesson's tests. Each later commit must build and pass on its own.
- **Port 7379**, not Redis's 6379, so our server never collides with a real Redis on the same machine. DiceDB uses the same port.

## Lesson 2: RESP, the language Redis speaks

Redis clients and servers talk in RESP (REdis Serialization Protocol): plain text over TCP, where the first byte of every value says what type it is. Once you can read and write RESP, any Redis client can talk to your server.

### The five types

| First byte | Type | Example on the wire | Meaning |
| --- | --- | --- | --- |
| `+` | Simple string | `+OK\r\n` | Short status text, no line breaks inside |
| `-` | Error | `-ERR unknown command\r\n` | An error message |
| `:` | Integer | `:42\r\n` | A 64-bit number |
| `$` | Bulk string | `$5\r\nhello\r\n` | Length first, then exactly that many bytes. `$-1` means nil |
| `*` | Array | `*2\r\n$3\r\nGET\r\n$1\r\nk\r\n` | A count, then that many values of any type |

Every command a client sends is an **array of bulk strings**. `GET k` goes over the wire as `*2\r\n$3\r\nGET\r\n$1\r\nk\r\n`.

### Why bulk strings carry a length

A simple string ends at the first `\r\n`, so it can't contain one. A bulk string says up front "the next 5 bytes are the value". The reader copies exactly 5 bytes without looking inside them, so the value can hold anything, even `\r\n` or raw binary. This is what makes Redis **binary safe** (Lesson 11).

### How we built it

`Resp.decodeOne(data, start)` looks at one byte and dispatches. Every reader returns a `Decoded(value, delta)` record: the parsed value, plus how many bytes it used. Arrays just call `decodeOne` again for each element, adding up the deltas.

```java
return switch (data[start]) {
    case '+' -> readSimpleString(data, start);
    case '-' -> readError(data, start);
    case ':' -> readInteger(data, start);
    case '$' -> readBulkString(data, start);
    case '*' -> readArray(data, start);
    default -> throw new IllegalArgumentException("unknown RESP type: " + (char) data[start]);
};
```

That `delta` turns out to matter a lot later. It tells pipelining (Lesson 10) exactly where the next command starts.

The encoder goes the other way: `encode("OK", true)` gives `+OK\r\n`, `encode("v", false)` gives `$1\r\nv\r\n`, and there's also `encodeError`, `encodeInteger` and `encodeNil`.

### Gotcha

The length in `$5` counts **bytes**, not characters. `naïve` has 5 characters but 6 bytes in UTF-8, so it goes out as `$6`.

## Lesson 3: Commands and PING

A request goes through three steps: decode the RESP array into a list of strings, turn that list into a command, then run the command to get reply bytes. PING is our first command because it needs no data.

### The command model

```java
public record RedisCmd(String cmd, List<String> args) {
    public static RedisCmd fromTokens(List<String> tokens) {
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("empty command");
        }
        String cmd = tokens.get(0).toUpperCase(Locale.ROOT);
        List<String> args = List.copyOf(tokens.subList(1, tokens.size()));
        return new RedisCmd(cmd, args);
    }
}
```

- **Upper-casing the name** means `ping`, `Ping` and `PING` all work. Redis command names are case-insensitive. Arguments keep their case.
- **`Locale.ROOT`** makes upper-casing ignore the machine's language setting. Under a Turkish locale, `"ping".toUpperCase()` gives `PİNG` with a dotted İ, and the command would never match.

### The dispatcher

`Eval.evalAndRespond` is one `switch` on the command name. Each command validates its own arguments and returns ready-to-send RESP bytes. Anything we don't know gets `-ERR unknown command 'X'`.

### PING's rules

| Request | Reply |
| --- | --- |
| `PING` | `+PONG` (simple string) |
| `PING hello` | `$5\r\nhello` (bulk string echo) |
| `PING a b` | `-ERR wrong number of arguments for 'ping' command` |

We copy Redis's exact error text everywhere. Client libraries and tests sometimes match on it.

## Lesson 4: A blocking TCP server

Our first server serves one client at a time. It accepts a connection, reads and answers until that client leaves, and only then accepts the next one. It works, and it shows exactly why Redis doesn't do it this way.

```java
for (;;) {
    try (Socket client = serverSocket.accept()) {
        serve(client);
    }
}
```

### What "blocking" means

`accept()` and `read()` are **blocking calls**: the thread stops and waits inside the operating system until a client connects or bytes arrive. While we're blocked in client A's `read()`, client B can connect, but nobody accepts or reads them.

Try it: open two `redis-cli` windows. The second one hangs until you quit the first.

### Why not one thread per client?

That's the classic fix, and it works for a while. But every client then costs a thread with its own stack (around 1 MB by default), and with thousands of mostly idle connections that adds up fast. Worse, threads touching the same `HashMap` need locks. Redis takes another route, which is the next lesson.

`SyncTcpServer` stays in the codebase as a reference, and it got pipelining and AOF replay later too. `Main` starts the async server.

## Lesson 5: The single-threaded event loop

Redis serves thousands of clients with **one thread**. It never waits on any single client. Instead it asks the operating system "which of my sockets have something ready right now?", handles only those, and asks again. That loop is the heart of Redis, and it's the heart of our server too.

### The OS does the watching

Every OS has a readiness API: **epoll** on Linux (Redis uses this), **kqueue** on macOS, and wepoll on Windows. You hand it a set of sockets, and one call sleeps until at least one is ready. Java wraps all of them behind one class, `java.nio.channels.Selector`. Our startup log prints which one we got (`KQueueSelectorImpl` on a Mac).

### The loop

```java
server.configureBlocking(false);
server.register(selector, SelectionKey.OP_ACCEPT);
for (;;) {
    selector.select(waitMillis);
    Iterator<SelectionKey> readyKeys = selector.selectedKeys().iterator();
    while (readyKeys.hasNext()) {
        SelectionKey key = readyKeys.next();
        readyKeys.remove();
        if (key.isAcceptable()) {
            accept(server, selector);
        } else if (key.isReadable()) {
            serve(key);
        }
    }
}
```

- **`configureBlocking(false)`**: sockets never put the thread to sleep. A read takes whatever bytes are there now, possibly zero.
- **`OP_ACCEPT` / `OP_READ`**: we tell the selector what we care about. The listening socket wants new connections; each client socket wants incoming bytes.
- **`readyKeys.remove()`**: Java never clears the ready set for you. Forget this line and you'll handle the same event again on every loop.

### Why one thread is enough, and even better

- **No locks.** Only one command ever runs at a time, so the store can be a plain `HashMap`. Every command is automatically atomic.
- **The CPU isn't the bottleneck.** A `GET` takes well under a microsecond. Most of a request's time is spent on the network, and the OS waits on that for all clients at once.
- **The catch:** one slow command stalls *every* client. That's why Redis warns about commands like `KEYS *`, and why our AOF rewrite (Lesson 12) blocks for now.

### Waking up with nothing to do

The loop also has to run background work, like active expiry (Lesson 8), even when no client sends anything. So we never call `select()` with no timeout. We work out how long until the next scheduled job and pass that as the timeout. DiceDB's Go version waits forever (`EpollWait(-1)`), so its cleanup only runs when some client happens to send a command.

## Lesson 6: The store, SET, GET and TTL

At its core, Redis is a hash map living in RAM. Ours is a `HashMap<String, RedisObject>`. All the data lives on the Java heap, and it's gone when the process stops (until Lesson 12).

### Storing a value *and* its expiry under one key

A map holds one value per key, but we need two facts: the value, and when it dies. The trick is to make the value a small object that holds both:

```java
public record RedisObject(String value, long expiresAtMillis) {
    public static final long NO_EXPIRY = -1;
    public boolean hasExpiry() { return expiresAtMillis != NO_EXPIRY; }
    public boolean isExpiredAt(long nowMillis) { return hasExpiry() && expiresAtMillis <= nowMillis; }
}
```

Redis does the same thing. Each value is a `robj` (Redis object) header wrapping the data, and its expiry times live in a second dictionary.

### Store a deadline, not a countdown

`SET k v EX 10` saves `expiresAtMillis = now + 10_000`, an absolute moment in time. We never store "10 seconds left", because that number goes stale the instant it's written. With a deadline, "expired?" is one comparison, and `TTL` is just `deadline - now`.

### The commands

| Command | Reply |
| --- | --- |
| `SET k v` | `+OK`; replaces any old value and clears its expiry |
| `SET k v EX 10` | `+OK`; expires in 10 seconds. `EX 0`, a negative value or overflow gives `ERR invalid expire time` |
| `GET k` | `$1\r\nv`, or `$-1` (nil) if missing |
| `TTL k` | Seconds left, rounded. `-1` = no expiry, `-2` = no such key |

The deadline maths uses `Math.addExact` / `multiplyExact`. A huge `EX` throws instead of silently wrapping around into the past.

### Testing time without waiting

`Store` and `Eval` never call `System.currentTimeMillis()`. They take a `java.time.InstantSource`. Production passes `InstantSource.system()`, and tests pass a `ManualClock` that only moves when the test calls `advanceMillis(10_000)`. Expiry tests run instantly and give the same result every time.

## Lesson 7: DEL, EXPIRE and passive expiry

An expired key has to disappear, but nothing in the computer fires an alarm when a deadline passes. Redis uses two strategies together. The first, **passive (lazy) expiry**, checks the deadline whenever someone touches the key.

### Passive expiry

```java
public RedisObject get(String key) {
    RedisObject object = data.get(key);
    if (object != null && object.isExpiredAt(clock.millis())) {
        remove(key);
        return null;
    }
    return object;
}
```

Every read goes through `Store.get`, so a dead key is never served. It's deleted the moment someone reads it. That check is what keeps the server correct: whatever else happens, no client ever sees an expired value.

The weakness: a key that nobody reads again stays in memory forever. That's what Lesson 8 fixes.

### The commands

| Command | Reply |
| --- | --- |
| `DEL k1 k2 k3` | `:n`, the number that actually existed and were removed. An expired key counts as already gone |
| `EXPIRE k 10` | `:1` if the deadline was set, `:0` if the key doesn't exist |
| `EXPIRE k 0` (or negative) | Deletes the key now, returns `:1`. This is real Redis behaviour |

`DEL` reuses `get()` to decide whether a key exists. That way an expired-but-not-yet-removed key returns 0, exactly like real Redis.

## Lesson 8: Active expiry by random sampling

The second strategy cleans up keys nobody reads. Ten times a second, the event loop picks 20 random keys that have an expiry and deletes the dead ones. If at least a quarter of them were dead, it goes again. This is Redis's `activeExpireCycle`, and it's a nice example of trading perfect for cheap.

### The algorithm

1. Pick 20 random keys from those with a deadline (keys with no expiry can't die, so we never look at them).
2. Delete the ones that have expired.
3. If 5 or more of the 20 were expired (25% or more), there are probably many more, so repeat.
4. Stop when fewer than 25% were expired, or when 25 ms have gone by. That time budget makes sure cleanup never stalls clients for long.

### Why sample instead of scanning everything?

Scanning a million keys on every tick would freeze the server for every client (Lesson 5). A random sample is a cheap estimate: if 3 of 20 are dead, about 15% of all keys are dead, which is low enough to leave alone. Redis trusts that statistic and moves on.

### The catch: stragglers are fine

Sampling can leave a few expired keys behind. We found this the hard way. A test that expected *every* dead key to be gone failed with 212 keys left instead of 200. That's not a bug. Those stragglers use a little memory, but **passive expiry (Lesson 7) still hides them** from every client. Active expiry is only about memory. Passive expiry is what keeps reads correct.

### Picking a random key in O(1)

A Java `HashMap` can't hand you a random key: you'd have to walk the whole thing. (Go's map iteration order is randomized, which is why DiceDB gets away with "just iterate". Java's order is fixed.) So `ExpiringKeys` keeps an `ArrayList` of keys plus a `HashMap` from key to its index. This is the classic "Insert Delete GetRandom O(1)" problem (LeetCode 380):

- **Random:** `keys.get(random.nextInt(size))`.
- **Remove:** move the *last* key into the removed key's slot, update its index, and pop the end. No shifting, so it's O(1).

### Scheduling it on the loop

The event loop tracks `nextExpiryCycleNanos` using `System.nanoTime()`. That clock only moves forward, so it's the right one for measuring intervals. `currentTimeMillis()` can jump if the system clock changes. Each pass waits in `select()` until either a socket is ready or the cycle is due, whichever comes first.

## Lesson 9: Eviction with a key limit

RAM runs out. When the store is full and a new key arrives, something has to go. That's **eviction**, and it's different from expiry: expiry removes keys whose time is up, while eviction removes live keys just to make room. We start with the simplest policy possible, "simple-first": throw out whichever key the map's iterator hands us first.

```java
public void put(String key, RedisObject object) {
    if (!data.containsKey(key) && data.size() >= keysLimit) {
        evictFirst();
    }
    ...
}
```

- **Overwriting doesn't evict.** `SET` on a key that already exists doesn't grow the map, so nothing needs to go.
- **An evicted key also leaves `ExpiringKeys`.** One private `remove()` keeps both structures in sync, so the active-expiry sampler never picks a key that no longer exists.
- **The limit is a key count (`KEYS_LIMIT = 5`)**, so it's easy to see in a demo. Real Redis limits **bytes** with `maxmemory`, and its default policy is `noeviction`: when full, writes fail with an OOM (out of memory) error.

### Why "first" isn't really first

When we filled k1 to k5 and added more, we evicted k1, then k2, then k3. It looks like the oldest keys go first, but that's a coincidence. A `HashMap` iterates in bucket order, and short strings like "k1" and "k2" have neighbouring hash codes, so they land in neighbouring buckets. With other key names the order looks random. Simple-first has no idea which keys are valuable, and that's the problem the next lessons fix:

| Policy | Picks | Cost | DiceDB commit |
| --- | --- | --- | --- |
| simple-first | Whatever iterates first | Free | done |
| allkeys-random | A random key | O(1) | 38f156a |
| approximated LRU | The least recently used of a small random sample | A few samples per eviction | a37c5f2 |

## Lesson 10: Pipelining and per-client query buffers

A client doesn't have to wait for each reply before sending the next command. It can send 100 commands in one write and read 100 replies back. That's **pipelining**: one network round trip instead of 100, often 10× the throughput or more. To support it, the server has to handle *any* chunk of bytes: several whole commands, half a command, or both.

### TCP is a stream, not messages

TCP guarantees the order of bytes, not where one write ends. Two commands sent at once can arrive in one `read()`, and one big command can arrive split across three reads. Every server has to cope with both cases.

### Per-client query buffer

Each connection gets its own `QueryBuffer`, attached to its `SelectionKey` when we accept it. Every read appends to it. Then `RequestHandler.handle` does this:

```java
while (consumed < data.length) {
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
    replies.writeBytes(execute(decoded.value()));
}
buffer.discard(consumed);
```

1. Decode and run every **complete** command, in order, appending each reply to one output.
2. Stop at the first **incomplete** command. Its bytes stay in the buffer for the next read.
3. Write all the replies back in **one** write.

### Incomplete vs broken

The decoder has to tell apart "not enough bytes yet" (wait for more) and "this is garbage" (give up). So `Resp` throws a dedicated `IncompleteException` for truncated input, and a plain `IllegalArgumentException` for an unknown type byte.

| Situation | What we do |
| --- | --- |
| Command cut off mid-way | Keep the bytes, answer what we can, wait |
| Garbage bytes (bad type byte) | `-ERR Protocol error`, drop the whole buffer (we can't find the next command boundary) |
| Valid RESP but a bad command (`*0`) | Error reply for that one command, keep going with the rest |
| Buffer over 16 MB | Error reply and disconnect, so one client can't eat all the RAM |

### Watch out for partial writes

A non-blocking `write()` can send only part of the bytes. `writeFully` loops until the whole reply is out. Real Redis instead keeps an output buffer and waits for the socket to be writable.

## Lesson 11: ECHO, binary safety and redis-cli --pipe

`redis-cli --pipe` is Redis's tool for bulk loading: it streams a file of commands as fast as it can. Getting it to work against our server turned up three things a real Redis server must do. The final run: `errors: 0, replies: 200`.

### How we debugged it

It failed with "Error reading replies from server" and nothing else. To see what the client was really sending, we pointed it at a fake server, `nc -l 7390`, and saved the raw bytes. At the very end, after our 200 commands, it sends this:

```text
\r\n*2\r\n$4\r\nECHO\r\n$20\r\n<20 random bytes>\r\n
```

That's how `--pipe` knows it's finished. It sends `ECHO` with a random 20-byte marker and waits until that exact marker comes back. All three fixes come from that one line.

### Fix 1: ECHO

`ECHO msg` replies with `msg` as a bulk string. We simply didn't have it.

### Fix 2: Skip blank lines between commands

The stray `\r\n` before `*2` looked like an unknown type byte to our decoder. That's a protocol error, which drops the whole buffer, `ECHO` included. Real Redis quietly skips empty lines between commands, so now we do too: `handle()` steps over any `\r` or `\n` before decoding the next command.

### Fix 3: Binary safety

The marker is random bytes, not text. Our decoder turned bytes into Java `String`s using **UTF-8**, and most random byte sequences aren't valid UTF-8. Invalid bytes become the replacement character `�`, so the bytes we echoed back weren't the bytes we got. The marker never matched.

The fix is to decode and encode with **ISO-8859-1 (Latin-1)**. Latin-1 maps each of the 256 byte values to exactly one `char` and back, so any bytes survive the round trip unchanged.

| Charset | Byte `0xFF` becomes | Encoded back to | Round trip |
| --- | --- | --- | --- |
| UTF-8 | `�` (invalid on its own) | `EF BF BD` (3 bytes) | Broken |
| ISO-8859-1 | `ÿ` | `FF` | Exact |

Real text still works. `SET name naïve` stores the 6 UTF-8 bytes as 6 Latin-1 chars and gives back the same 6 bytes, so `redis-cli` shows `naïve`. The server never needs to know what the bytes *mean*.

The cleaner long-term fix is to store values as `byte[]` and never make `String`s at all. Latin-1 gets us the same guarantee with a one-word change.

## Lesson 12: AOF persistence

Everything so far vanishes when the process stops. An **AOF (append-only file)** fixes that by saving data as the commands that would rebuild it. On restart, the server replays the file through its normal command path, and the data is back. Our version writes the file when you run `BGREWRITEAOF` and replays it at startup.

### The file is just RESP

There's no special file format. The file is exactly the bytes a client would send:

```text
*3\r\n$3\r\nSET\r\n$4\r\nname\r\n$6\r\nnaïve\r\n
*5\r\n$3\r\nSET\r\n$7\r\nsession\r\n$3\r\nabc\r\n$4\r\nPXAT\r\n$13\r\n1797683792553\r\n
```

So loading it reuses everything we already have: `RequestHandler.replayAof()` puts the file's bytes into a `QueryBuffer` and calls the same `handle()` a client goes through. The decoder, pipelining and every command just work.

### Rewrite: a snapshot as commands

`Aof.rewrite(store)` walks every live key (`Store.forEachLive` skips expired ones) and writes one `SET` per key.

### Decisions

- **Save the deadline, not the countdown.** A key with 100 seconds left is written as `SET k v PXAT <absolute ms>`, not `EX 100`. With `EX`, every restart would hand the key a fresh 100 seconds. With `PXAT`, it dies at the same moment no matter when we reload. (`PXAT` is a real Redis option, and we added it to `SET`.) DiceDB left expiry as a TODO.
- **Write to a temp file, then rename.** We write to `myredis.aof.tmp`, `force()` it to disk (fsync), then `Files.move(..., ATOMIC_MOVE)` over the real file. A rename is atomic, so a crash leaves either the old complete file or the new complete file, never half of one. DiceDB wrote straight into the live file.
- **Actually load it.** DiceDB's commit only writes the file. We replay it on startup, so it really survives a restart.
- **Tests never touch your real file.** The server uses `myredis.aof` in the working directory, and tests use JUnit `@TempDir` folders. `*.aof` is in `.gitignore`.

### Not done yet (honest gaps)

- **It isn't really "BG" (background).** The rewrite runs on the event loop and blocks every client while it writes. Real Redis calls `fork()`: the child process gets a copy-on-write snapshot of memory and writes it while the parent keeps serving clients. Java can't fork the JVM, so a fair version would snapshot the data and write it on another thread.
- **No per-command appends.** Real AOF appends every write command as it happens, with an `appendfsync` setting (`always`, `everysec`, `no`) choosing how often to sync to disk. Ours only snapshots when asked, so anything written after the last rewrite is lost in a crash.

**Status:** done. 78 tests, plus a live restart check.

## Lesson 13: Object encodings and INCR

To a client, every value we store is just a string. Inside, Redis keeps two separate facts about each value: its **type** (what the user sees: string, list, hash...) and its **encoding** (how the bytes are actually laid out in memory). The same type can be stored in different ways, and Redis picks the cheapest one that fits. `INCR` is the first command that cares.

### Type vs encoding

| Encoding | Used when | What Redis saves |
| --- | --- | --- |
| `int` | The value is a whole number that fits in 64 bits, written the normal way (`42`, `-7`) | Stores the number itself inside the object header, with no separate string. `INCR` can just add 1 |
| `embstr` | Short text, 44 bytes or less | One memory allocation that holds both the object header and the text, side by side |
| `raw` | Anything longer | Two allocations: the header, plus a pointer to a separate string buffer |

You can check any key with `OBJECT ENCODING key`:

```text
> SET n 10          > SET name naive      > SET bio <50 x's>
> OBJECT ENCODING n > OBJECT ENCODING name > OBJECT ENCODING bio
int                 embstr                 raw
```

### Why 44 bytes?

Redis's memory allocator (jemalloc) hands out memory in size classes, and 64 bytes is one of them. A Redis object header is 16 bytes, the small string header is 3 bytes, and the string ends with a 1-byte `\0`. 16 + 3 + 1 = 20, and 64 − 20 = **44**. So a string of 44 bytes or less fits header and text into a single 64-byte block: one allocation, one cache line, one free.

### Packing two facts into one byte

Redis stores type and encoding as two 4-bit fields of the object header. DiceDB copies that idea with one `uint8`: the type sits in the top 4 bits, and the encoding in the bottom 4. We do the same in `TypeEncoding`:

```java
public static byte pack(int type, int encoding) {
    return (byte) (type | encoding);
}

public static int encoding(byte typeEncoding) {
    return typeEncoding & 0b0000_1111;
}
```

`RedisObject` gained a third field, `byte typeEncoding`. Its old two-argument constructor still works and works the encoding out from the value, so `SET`, `EXPIRE` and AOF replay all pick the right encoding without changes.

### Deciding the encoding

```java
public static byte forString(String value) {
    if (isCanonicalLong(value)) {
        return pack(TYPE_STRING, ENCODING_INT);
    }
    if (value.length() <= EMBSTR_MAX_BYTES) {
        return pack(TYPE_STRING, ENCODING_EMBSTR);
    }
    return pack(TYPE_STRING, ENCODING_RAW);
}
```

`value.length()` really is the byte count here, because of Lesson 11: every char we store is exactly one Latin-1 byte.

### Gotcha: "looks like a number" isn't enough

Java's `Long.parseLong` happily accepts `"007"` and `"+5"`. Real Redis doesn't treat those as integers, because turning them back into text gives `"7"` and `"5"`: the user would get different bytes back. So a value only gets `int` if it **round-trips**: `Long.toString(Long.parseLong(v)).equals(v)`. That's why `INCR` on `007` fails in Redis, and in ours.

### INCR

| Request | Reply |
| --- | --- |
| `INCR counter` (holds `41`) | `:42` |
| `INCR fresh` (missing) | `:1`; a missing key counts as `0` |
| `INCR name` (holds `hello`) | `-ERR value is not an integer or out of range` |
| `INCR max` (holds 2⁶³−1) | `-ERR increment or decrement would overflow` |

- **The encoding is the check.** `INCR` doesn't parse the value to find out if it's a number. It looks at the encoding: not `int`, not allowed.
- **Overflow is caught** with `Math.incrementExact`, the same trick as the expiry maths in Lesson 6.
- **The expiry is kept.** `INCR` writes a new `RedisObject` with the same deadline, so a counter with a TTL keeps counting down. Real Redis does the same.
- **Atomic for free.** Because of the single-threaded event loop (Lesson 5), two clients running `INCR` at the same moment can never both read 41 and both write 42. This is why people use Redis for counters and rate limiters.

### Honest gap

We only *label* the encoding. The value is still a Java `String` in every case, so we don't get Redis's memory savings yet. The label is what matters for behaviour (`INCR`, `OBJECT ENCODING`), and it sets us up to store real `long`s later.

### Questions I had along the way

**Q: When I send `SET k 5`, how does the server know 5 is an int and not a string?**

The client never says. RESP has no "number" argument, so `5` arrives as a one-byte bulk string: `$1\r\n5\r\n`. The server looks at those bytes and guesses, using three checks in order:

1. Does it parse as a 64-bit number, *and* does turning that number back into text give the exact same bytes? → `int`
2. Otherwise, is it 44 bytes or less? → `embstr`
3. Otherwise → `raw`

| You send | Number check | Length | Encoding |
| --- | --- | --- | --- |
| `5` | parses, and comes back as `"5"` ✓ | — | `int` |
| `-42` | ✓ | — | `int` |
| `007` | parses to 7, but comes back as `"7"` ✗ | 3 | `embstr` |
| `hello` | doesn't parse ✗ | 5 | `embstr` |
| 50 x's | ✗ | 50 | `raw` |

The guess runs again on every write: `SET k 5` gives `int`, then `SET k hello` turns the same key into `embstr`.

**Q: So the encoding is "what type we store it as"?**

Almost. Two different labels are at play:

- **Type** comes from the *command*, never from the value. `SET` always makes a string. `LPUSH` would make a list and `HSET` a hash. The type decides which commands are allowed on a key.
- **Encoding** is how that type is laid out in memory inside the server. The server picks it, and the user mostly never sees it.

**Q: Why exactly 44? Where does that number come from?**

It's whatever is left over in a 64-byte block. Redis wants the object header and the text to sit together in one 64-byte piece of memory:

```text
|<--------------------------- 64 bytes --------------------------->|
| robj header (16) | sds header (3) |   text (up to 44)  | \0 (1) |
```

- **64 bytes** is one of jemalloc's size classes, and also one CPU cache line (more in the deep dive below).
- **robj header, 16 bytes:** type + encoding (1 byte together), LRU clock (3 bytes), refcount (4), pointer to the data (8).
- **sds header, 3 bytes:** Redis's own string keeps its length (1), allocated size (1) and a flags byte (1).
- **`\0`, 1 byte:** C strings end with a zero byte.

16 + 3 + 1 = 20, and 64 − 20 = **44**. Before Redis 3.2 the string header was 8 bytes, so the limit was 64 − 16 − 8 − 1 = **39**. The number isn't magic; it moves whenever the headers change.

| | embstr (≤ 44) | raw (> 44) |
| --- | --- | --- |
| Allocations | 1 | 2 |
| Frees | 1 | 2 |
| Cache | Usually one cache line | A pointer jump to somewhere else |

In Java this is only a label, because the JVM decides where objects live. We keep 44 so `OBJECT ENCODING` matches real Redis.

## Deep dive: How memory works

The 44-byte question opened a door: to really understand why Redis lays out bytes the way it does, you need to know how memory works under your program. This section goes slowly, one step at a time, in the order the questions came up.

**The plan:**

1. Memory is a row of numbered bytes
2. Stack vs heap: where your program's data lives
3. Asking for memory: `malloc`, `free`, and what the allocator does
4. Size classes: why asking for 50 bytes gets you 64
5. CPU caches and cache lines: why being close in memory is fast
6. Alignment and padding: why structs are bigger than you'd expect
7. Redis's `robj` and `sds`, byte by byte
8. How Java does all of this differently

### Step 1: Memory is a row of numbered bytes

Picture RAM as a very long street of tiny houses. Each house holds **one byte** (8 bits, a number from 0 to 255), and each house has a house number: its **address**.

```text
address:  1000  1001  1002  1003  1004  1005 ...
value:     72   101   108   108   111    0   ...
           'H'  'e'   'l'   'l'   'o'   end
```

That's the string "Hello": five bytes in a row, then a zero byte marking the end. That zero byte is the `\0` in the 44 calculation.

A **pointer** is just a variable that holds an address. "The text starts at house 1000" is a pointer. Redis's object header holds one, pointing at the value.

### 32-bit vs 64-bit

The "bits" of an architecture mostly tell you **how big an address is**:

| | Address size | Largest address | Memory you can point at |
| --- | --- | --- | --- |
| 32-bit | 4 bytes | ~4.29 billion | **4 GB** |
| 64-bit | 8 bytes | ~18 quintillion | Practically unlimited |

That's why old 32-bit Windows couldn't use more than 4 GB of RAM: it ran out of house numbers. On a 64-bit machine **every pointer takes 8 bytes**, and that's 8 of the 16 bytes in Redis's object header. On a 32-bit machine the header would be 12 bytes and the leftover wouldn't be 44. The 44 is a 64-bit number.

**Check yourself:** an array of 1,000 pointers takes how many bytes on 64-bit? On 32-bit?

### What RAM physically is

**Q: RAM is just capacitors storing electrical charge, right? And my program talks to registers to store data in them?**

The first half is right. Main memory is **DRAM** (dynamic RAM), and each bit is a tiny capacitor plus a transistor acting as its gate:

- Charged means 1, empty means 0. Eight of them make one byte, one house on our street.
- Capacitors leak, so the memory controller **refreshes** every row about every 64 ms. That's the "dynamic" in DRAM.

The correction: **registers are not in RAM.** They're a handful of slots inside the CPU itself.

```text
  CPU chip                                     RAM sticks
 ┌────────────────────────────────┐           ┌──────────────┐
 │ registers  (~16 slots, 8 bytes)│           │ DRAM          │
 │ L1 cache   (~64 KB)            │ ◄──bus──► │ capacitors    │
 │ L2 / L3 cache (MBs)            │           │ (GBs)         │
 └────────────────────────────────┘           └──────────────┘
   fastest, tiny  ───────────────────────────►  slow, huge
```

- **Registers** are where the CPU does maths. It can't add two numbers sitting in RAM; it loads them into registers first.
- **Caches** are SRAM (flip-flop circuits, no capacitors): faster, pricier, smaller.
- **RAM** is big and cheap, but a trip there is roughly 100× slower than a register.

### How Java code reaches the hardware

1. `javac` turns Java into bytecode.
2. The JVM's JIT compiler turns hot bytecode into real machine code.
3. That machine code is instructions like *load 8 bytes from address X into register R1*, *add 1 to R1*, *store R1 back to address X*. That is literally our `INCR`.
4. The CPU checks its caches first and only goes out to the capacitors on a miss. It never fetches a single byte from RAM: it always pulls 64 bytes at a time (Step 5).

One more detail for later: the addresses your program sees aren't real capacitor locations. The OS gives every program its own **virtual** address street and maps it onto physical RAM behind the scenes.

### Step 2: Stack vs heap

**Q: Now that we know how memory exists physically, how do the stack and the heap work?**

Your program's virtual address street (Step 1) is split into regions:

```text
high addresses
 ┌──────────────────┐
 │ stack            │  ↓ grows down, one per thread
 │                  │
 │   (free space)   │
 │                  │
 │ heap             │  ↑ grows up
 ├──────────────────┤
 │ globals / static │
 │ code (text)      │
 └──────────────────┘
low addresses
```

**The stack is a pile of trays.** Every function call puts a **frame** on top. The frame holds that call's local variables, its arguments and where to return to. When the function returns, its frame comes off.

```text
evalIncr() called          evalIncr() returns
┌──────────────┐
│ evalIncr     │ key, incremented
├──────────────┤          ┌──────────────┐
│ evalAndResp. │          │ evalAndResp. │
├──────────────┤          ├──────────────┤
│ handle()     │          │ handle()     │
└──────────────┘          └──────────────┘
```

- **Why it's fast:** one CPU register, the **stack pointer**, marks the top. Making room is literally "subtract 32 from the stack pointer", and freeing it is "add 32 back". No searching, no bookkeeping.
- **The catch:** it's small (usually 8 MB for a main thread, about 512 KB to 1 MB for a Java thread, the "1 MB per thread" from Lesson 4), sizes must be known up front, and the data is gone the moment the function returns. Recurse too deep and you run off the end: `StackOverflowError`.

**The heap is a warehouse.** You ask for a box of any size, at any time, and it stays until someone throws it out.

- **In C:** `malloc(64)` returns a pointer to 64 bytes, and you must call `free()` later. Forget, and you leak memory. Free it twice, and you corrupt it.
- **In Java:** `new` puts the object on the heap, and the **garbage collector** frees it once nothing points to it.
- **Why it's slower:** the allocator has to *find* a free spot that fits and keep track of what's in use (Step 3).

| | Stack | Heap |
| --- | --- | --- |
| Lifetime | Until the function returns | Until freed (C) or unreachable (Java) |
| Size | Small, fixed per thread | As much as the machine has |
| Speed | Move one register | Search for space, keep records |
| Who cleans up | Automatic | You (C) or the garbage collector (Java) |

**In our own code:**

```java
long incremented = Math.incrementExact(...);
store.put(key, new RedisObject(Long.toString(incremented), ...));
```

`incremented` is a local, so it sits in `evalIncr`'s stack frame and dies when it returns. The `RedisObject` must outlive the function so the next `GET` can find it, so it goes on the heap, and the `HashMap` holds a pointer to it. **Every Redis value lives on the heap**, which is why Redis cares so much about how heap allocation works.

**Check yourself:** in `handle()` we write `ByteArrayOutputStream replies = new ByteArrayOutputStream()`. Which part is on the stack, and which on the heap?

**Q: Shouldn't all of it be on the heap? Maybe `replies` stays on the stack and the `ByteArrayOutputStream` goes on the heap?**

Yes, that second guess is exactly right. The one fix is in the wording: `replies` isn't an object. It's a **reference**, an 8-byte variable holding the address of the object.

```text
 STACK (handle's frame)            HEAP
┌──────────────────────┐        ┌───────────────────────────┐
│ replies = 0x7f3a10 ──┼──────► │ ByteArrayOutputStream     │
│ data    = 0x7f9c40   │        │   count = 0               │
│ consumed = 0         │        │   buf ────────────────────┼──► byte[32] (also heap)
└──────────────────────┘        └───────────────────────────┘
```

- **`new ByteArrayOutputStream()`** builds the object on the heap. Inside it is another pointer, to a `byte[]` buffer, and that's on the heap too.
- **`replies`** is a local, so its 8 bytes sit in `handle()`'s stack frame.
- **`consumed`** is an `int` local, so the number itself lives on the stack. There's no heap object at all.

The rule in Java:

- Locals of a primitive type (`int`, `long`, `boolean`...): the value itself is on the stack.
- Locals of an object type: the **reference** is on the stack, and the **object** is always on the heap.
- Fields inside an object live wherever the object lives, which is the heap.

When `handle()` returns, its frame is thrown away, along with the `replies` reference. Nothing points at that `ByteArrayOutputStream` any more, so the garbage collector can reclaim it later. The reply bytes survive only because `toByteArray()` copied them into a new array that we returned.

(Footnote: the JIT is allowed to cheat. If it can prove an object never leaves a method, *escape analysis* may break it into plain stack locals and skip the heap entirely. The model above is still the right way to think about it.)

**Q: So stack and heap is just my bytecode telling the hardware "I need this many bytes in registers and this many in RAM"?**

Close, but one big mix-up: **the stack is not the registers. Both the stack and the heap are in RAM.** They're two regions of the same memory, used by two different conventions.

```text
 CPU                                   RAM (one long street of bytes)
┌─────────────────────┐          ┌──────────────────────────────────────┐
│ registers           │          │ code │ globals │ heap ↑ ... ↓ stack │
│   stack pointer ────┼────────► │                              ▲       │
│   R1, R2, ...       │          │                         top of stack │
└─────────────────────┘          └──────────────────────────────────────┘
```

- **Registers** are ~16 scratch slots inside the CPU where the actual maths happens. Neither the stack nor the heap lives there.
- **The stack** is a chunk of RAM. One register, the stack pointer, just *remembers where its top is*. The register holds an address, not your data.
- **The heap** is another chunk of the same RAM.

**The hardware doesn't know which is which.** To the CPU it's all just addresses. "Stack" and "heap" are rules the software agrees on:

- **The stack** is managed by the compiled code itself: every function starts with "move the stack pointer down by N bytes" and ends with "move it back".
- **The heap** is managed by an allocator, `malloc` in C or the JVM's heap manager in Java, which hands out free pieces and keeps records.
- **The OS** sits underneath both. It hands the program RAM in 4 KB pages (16 KB on Apple Silicon), and decides where those pages really are in the capacitors (virtual memory, Step 1).

And one small fix: bytecode never talks to the hardware. The JVM's JIT turns it into machine code first, and that machine code is what moves the stack pointer and reads/writes RAM.

### Step 3: Asking for memory: malloc, free and the allocator

**Q: How does the allocator find me a free piece of the heap, and why is that slower than the stack?**

**Where the heap comes from.** The allocator (`malloc` in C) doesn't ask the OS for every little request. That would be a slow system call each time. Instead it grabs big chunks from the OS (with `mmap`, in pages) and slices them up itself.

**Every block carries a hidden header.** When you call `malloc(24)`, the allocator reserves a bit more and writes its own notes just *before* the address it gives you:

```text
             what you get back
                    ▼
┌──────────────┬─────────────────────────┐
│ header       │ your 24 bytes           │
│ size=32, used│                         │
└──────────────┴─────────────────────────┘
```

That's how `free(p)` knows how big the block was: it peeks at the header just before `p`.

**Finding a free spot: the free list.** The simplest allocator keeps a linked list of free blocks and, on every `malloc`, walks it looking for one big enough ("first fit"):

```text
heap:  [used 32][FREE 16][used 64][FREE 128][used 16][FREE 48]
free list:        ●───────────────►●──────────────────►●

malloc(40):
  FREE 16?  too small → next
  FREE 128? fits → split it into [used 48][FREE 80]
```

**Giving it back.** `free(p)` marks the block free and puts it back on the list. If its neighbour is free too, the two are **merged** (coalesced) into one bigger block, so the heap doesn't crumble into tiny pieces.

**The enemy: fragmentation.** After lots of mixed-size mallocs and frees, the heap looks like Swiss cheese:

```text
[used][free 16][used][free 24][used][free 16][used][free 32]
```

There are 88 free bytes in total, but `malloc(40)` can't use any of them, because no single hole is 40 bytes. That wasted space is **fragmentation**, and it's a big reason Redis reports `mem_fragmentation_ratio` in `INFO`.

**Why the heap is slower than the stack:**

| Stack | Heap |
| --- | --- |
| One instruction: move the stack pointer | Search a list for a block that fits |
| No records at all | Write a header, split blocks, merge on free |
| Frees itself on return | Someone must call `free` (or a GC must run) |
| Data is packed tight at the top | Blocks are scattered, so more cache misses (Step 5) |
| One stack per thread, no sharing | Shared by all threads, so it needs locks or per-thread pools |
| — | Sometimes has to ask the OS for more pages (a system call) |

**Why Redis cares.** With millions of small values, every allocation's header, rounding and fragmentation adds up. That's why Redis uses jemalloc, which avoids the slow search by sorting blocks into fixed **size classes** (Step 4), and why `embstr` squeezes header and text into *one* allocation instead of two.

**The Java twist** (more in Step 8): the JVM doesn't use a free list for new objects. Each thread gets its own chunk of heap (a TLAB) and just bumps a pointer forward, almost as cheap as the stack. The cost shows up later instead, when the garbage collector has to clean up.

**Check yourself:** `embstr` uses one allocation and `raw` uses two. Using what you know now, name two reasons the one-allocation version is cheaper.

**Q (my answer to the check): one allocation is faster because one pointer covers both, while `raw` has to keep track of two completely different locations?**

That's the right idea: it's about **locality**. One small correction first: `embstr` still has a pointer in its header. It just points to the bytes *right next to* the header, in the same block:

```text
embstr: one allocation
┌──────────── 64 bytes ────────────┐
│ robj header │ sds hdr │ "hello\0" │   ← ptr points 16 bytes ahead
└─────────────────────────────────┘

raw: two allocations
┌─────────────┐            ┌──────────────────────────┐
│ robj header │── ptr ───► │ sds hdr │ "long text..." │   ← somewhere else entirely
└─────────────┘            └──────────────────────────┘
```

So reading an `embstr` value means one trip to memory, and it's probably already in the same cache line as the header. Reading a `raw` value means following a pointer to a second, unrelated place: a likely cache miss (Step 5). Chasing pointers across memory is one of the most expensive things a CPU does.

Four reasons in all, and the first is yours:

1. **Locality:** header and text sit together, so one memory trip and often one cache line.
2. **One `malloc` instead of two:** the free-list search, splitting and bookkeeping from Step 3 happen once.
3. **One `free` instead of two:** deleting the key gives one block back.
4. **One hidden allocator header instead of two, and fewer leftover holes:** less wasted space, less fragmentation.

The price: an `embstr` can't grow in place. Append to it and Redis has to turn it into a `raw` string. That's why Redis treats `embstr` as read-only.

### Step 4: Size classes: why asking for 50 bytes gets you 64

The free list from Step 3 has two problems: searching for a fit is slow, and mixed sizes make Swiss cheese. Modern allocators like **jemalloc** (Redis's default) solve both with one idea: **only hand out a few fixed sizes**.

**Size classes.** Every request is rounded up to the nearest class:

```text
8  16  32  48  64  80  96  112  128  160  192  224  256  320 ...
```

`malloc(50)` gets 64. `malloc(65)` gets 80. Small classes are close together, and they spread out as sizes grow, so the rounding never wastes more than about 20%.

**Slabs: one size per shelf.** jemalloc takes a run of pages and cuts it into equal slots, all of *one* class. A small bitmap says which slots are taken:

```text
slab for class 64 (one page cut into 64-byte slots)
┌────┬────┬────┬────┬────┬────┬────┬────┐
│used│used│FREE│used│FREE│FREE│used│... │
└────┴────┴────┴────┴────┴────┴────┴────┘
bitmap: 1 1 0 1 0 0 1 ...
```

**`malloc(50)` now goes:**

1. Round 50 up to class 64.
2. Go to the 64-byte slab.
3. Find the first 0 in the bitmap (one CPU instruction can scan 64 bits at once).
4. Flip it to 1 and return that slot's address.

**`free(p)`:** work out which slab `p` is in, and flip its bit back to 0.

**What this fixes compared with the free list:**

| Free list (Step 3) | Size classes + slabs |
| --- | --- |
| Walk a list to find a fit | Jump straight to the right shelf, scan a bitmap |
| A header on every block | No per-block header: the slab knows the size of everything on it |
| Split and merge blocks | Never split or merge: every slot on a shelf is the same size |
| Holes of random sizes | A freed slot fits the next request of that class exactly |
| One shared heap, locks | Per-thread caches of free slots, so mostly no locks |

**The price: internal fragmentation.** Ask for 50, get 64, and 14 bytes sit unused *inside* your block. That's predictable, bounded waste instead of random holes, and it's a good trade.

**Back to Redis's 44.** An `embstr` asks for header + text in *one* allocation: 16 (robj) + 3 (sds header) + text + 1 (`\0`).

| Value length | embstr would ask for | Size class |
| --- | --- | --- |
| 5 (`hello`) | 25 | 32 |
| 30 | 50 | 64 |
| **44** | **64** | **64, exactly full** |
| 45 | 65 | 80, so Redis switches to `raw` here |

So 44 is the longest string whose whole object still lands in the 64-byte class. Redis also asks jemalloc how big the slot it got really is, and records that in the sds header. So a 25-byte request knows it actually has 32 bytes to grow into.

**Check yourself:** for a 10-byte value, how many bytes would the embstr allocation ask for, and which size class would it land in?

**Q: The size classes look random. 8 → 16 adds 8, 16 → 32 adds 16, then 128 → 160 adds 32. How are these sizes decided?**

First, these are **bytes**, not bits. The pattern is: **every doubling is split into 4 equal steps**, so the step grows as the sizes grow.

| Range | Step | Classes |
| --- | --- | --- |
| tiny | — | 8 |
| 16 → 64 | 16 (the minimum) | 16, 32, 48 |
| 64 → 128 | 16 | 64, 80, 96, 112 |
| 128 → 256 | 32 | 128, 160, 192, 224 |
| 256 → 512 | 64 | 256, 320, 384, 448 |
| 512 → 1024 | 128 | 512, 640, 768, 896 |

Step = (start of the range) ÷ 4. From 64 up, every range has exactly four classes. Below 64, the step can't go under 16, because on 64-bit machines `malloc` must return addresses that are multiples of 16 (alignment, Step 6), so that range only gets three classes.

**Why grow the step instead of keeping it fixed?** It keeps the *percentage* wasted roughly the same at every size:

- The worst case in each range is asking for one byte more than a class. For example, 129 → 160 wastes 31 of 160 bytes, about 19%. Across the table, waste stays around 20% or less.
- **Only powers of two** (64, 128, 256...) would be simpler, but asking for 65 would give you 128: almost half wasted.
- **A fixed step of 8 or 16 for everything** would mean thousands of classes. Each class needs its own shelves (slabs), so memory would be spread across lots of half-empty shelves, which is fragmentation again.

Four steps per doubling is the middle ground jemalloc chose.

**Q: And `malloc`, is that a Java thing? What exactly is it?**

No. `malloc` ("memory allocate") is a function from the **C standard library**. Any C or C++ program calls it to get heap memory, and calls `free` to give it back. Redis is written in C, so every Redis value starts with a `malloc` call.

- **The default `malloc`** comes from the system's C library: glibc's on Linux, Apple's libmalloc on your Mac.
- **jemalloc** is a different implementation of the same function, a drop-in replacement. Redis links it in when it's built, so `malloc` calls in Redis go to jemalloc's size classes and slabs instead.

**Java doesn't call `malloc` for your objects.** When the JVM starts, it reserves one big heap from the OS (the `-Xmx` size) and manages that memory itself. `new RedisObject(...)` just bumps a pointer inside that heap (Step 3's Java twist), and the garbage collector does the freeing. The JVM itself is written in C++ and uses `malloc` for its own internal bookkeeping, but your Java code never touches it. That's also why our `embstr` is only a label (Step 8).

**Q: Why were we having this whole conversation? It's all linked to the 44, right?**

Yes. Every step is one link in the chain that explains that number:

1. Every Redis value lives on the **heap** (Step 2).
2. Heap memory comes from an **allocator**, and every allocation has a cost (Step 3).
3. jemalloc hands out **fixed size classes**, and **64** is one of them (Step 4).
4. An `embstr` packs header + text into **one** allocation, and 16 + 3 + 1 = 20 leaves **44** bytes of text in a 64-byte slot.
5. Why fight so hard for *one 64-byte block*? Because that's how the CPU reads memory: Step 5.

### Step 5: CPU caches and cache lines

**Memory has layers, and each one is much slower than the one above.** Rough numbers for a modern machine:

| Where the data is | Time to get it | If 1 ns were 1 second |
| --- | --- | --- |
| Register | ~0.3 ns | instant |
| L1 cache (~64–128 KB per core) | ~1 ns | 1 second |
| L2 cache (MBs) | ~4 ns | 4 seconds |
| L3 cache (tens of MBs, shared) | ~15 ns | 15 seconds |
| RAM | ~80–100 ns | 1.5 minutes |

Going all the way to RAM is roughly **100× slower** than L1. While it waits, the CPU could have run hundreds of instructions.

**The CPU never fetches one byte. It fetches a whole cache line.** When you read a single byte from RAM, the CPU pulls in the **64-byte block** around it (128 bytes on Apple Silicon) and keeps it in cache. The next read anywhere in that block is nearly free.

```text
you read byte 1000
RAM:   ... [ 960 ............ 1000 ............ 1023 ] ...
                └──────── whole 64-byte line copied into L1 ────────┘
then reading 1001, 1002 ... 1023 → already in L1, ~1 ns each
```

That's **spatial locality**: data that's used together should sit together. The CPU even has a **prefetcher** that spots you walking forward through memory and loads the next lines before you ask.

**Why pointer chasing is so expensive.** Following a pointer means "go to some other address". If that address isn't in a cache line we already have, the CPU stalls for a full trip to RAM, about 100 ns, before it can even see the next pointer.

**Back to Redis:**

```text
embstr: one 64-byte slot = one cache line
[ robj header | sds hdr | "hello..." ]       → 1 trip to RAM, at most

raw: two allocations in different places
[ robj header ] ──ptr──► [ sds hdr | "long text..." ]
      trip 1                     trip 2      → 2 trips, ~2× the wait
```

jemalloc's 64-byte slots start at multiples of 64, so on a 64-byte-line machine an `embstr` fills **exactly one cache line**. Reading a key's value costs one memory trip instead of two. Across millions of `GET`s, that's the payoff behind the 44.

**Check yourself:** summing a 1-million-element `int[]` versus walking a 1-million-node linked list of `Integer`s. Which is faster, and why, in terms of cache lines?

**Q (my answer to the check): the array is faster because it's in one place, so we don't have to traverse it, we get it in one go?**

Right answer, with one refinement: we still walk through *both* one by one. The difference is **how many trips to RAM** that walk costs.

**The `int[]`:** one solid block of 4 million bytes (1,000,000 × 4).

```text
[ 1 | 2 | 3 | ... | 16 ][ 17 | 18 | ... | 32 ][ ... ]
 └── one 64-byte line ──┘└── next line ──────┘
```

- One 64-byte cache line holds **16 ints**, so one trip to RAM pays for 16 elements.
- About 62,500 lines in total, and the **prefetcher** sees us walking forward and loads lines before we need them. Most reads hit L1.

**The linked list:** every element is its own little heap object, placed wherever the allocator found room.

```text
[Node]──►        [Node]──►    [Node]──► ...
  └─►[Integer 1]    └─►[Integer 2]  └─►[Integer 3]
```

- Each step means two pointer jumps: Node → its `Integer`, and Node → the next Node. Each jump can be a cache miss, about 100 ns.
- The prefetcher can't help. It doesn't know where the next node is until the current one has arrived.
- It's bigger too: about 4 bytes per element in the array, versus roughly 40 for a Node plus an `Integer` object.

In practice the array is often **10× or more faster**, even though both are "just a loop". Same algorithm, same big-O, and a completely different speed. That's locality, and it's the same reason `embstr` beats `raw`.

### Step 6: Alignment and padding

**The rule: a value should start at an address that's a multiple of its own size.** A 4-byte `int` starts at a multiple of 4, and an 8-byte `long` or pointer at a multiple of 8. That's **natural alignment**.

```text
address:  0   1   2   3   4   5   6   7   8   9  10  11  12  13  14  15
          [──────── long, aligned ─────]
                  [──────── long, misaligned (starts at 2) ─────]
```

**Why the CPU cares:**

- The CPU moves data in aligned chunks. An aligned 8-byte value comes in one piece. A misaligned one can **straddle two cache lines**, which means two fetches and stitching the halves together.
- Some CPUs simply refuse misaligned loads and crash the program. Others allow them but run slower.
- Atomic instructions, the ones that make multithreaded counters safe, generally require alignment.

**Padding: the compiler inserts empty bytes to keep fields aligned.** In C:

```c
struct Bad  { char a; long b; char c; };   // 24 bytes
struct Good { long b; char a; char c; };   // 16 bytes
```

```text
Bad:   [a][· · · · · · ·][b b b b b b b b][c][· · · · · · ·]   = 24
        1     7 padding        8           1     7 padding

Good:  [b b b b b b b b][a][c][· · · · · ·]                     = 16
             8           1  1   6 padding
```

Same three fields, and 8 bytes saved just by **ordering them biggest first**. The padding at the end is there so that in an array of these structs, every element's `long` is still aligned.

**Where the "minimum step 16" came from (Step 4).** `malloc` doesn't know what you'll put in your bytes, so it must return an address aligned for the *strictest* type on the machine. On 64-bit systems that's 16 bytes (some vector and `long double` types). So every `malloc` result is a multiple of 16, and the small size classes go up in 16s.

**How Redis's headers dodge padding.**

- **`robj` is exactly 16 bytes with no waste.** Redis packs type (4 bits) + encoding (4 bits) + LRU clock (24 bits) into one 32-bit chunk, then the 4-byte refcount. That's 8 bytes, so the 8-byte pointer lands perfectly on offset 8.

```text
offset: 0         4          8                       16
        [type|enc|lru][refcount][        ptr         ]
            4 bytes    4 bytes        8 bytes        = 16, zero padding
```

- **The sds header is 3 bytes, not 4 or 8**, because Redis marks it `__attribute__((packed))`, which tells the compiler "no padding here". That's safe because its fields are single bytes, and the text after it is plain chars, which need no alignment.

Without those tricks the header math would be bigger, and the 44 would be smaller.

**Java does this for you:** the JVM lays out each object's fields itself, groups them by size to cut padding, and lines every object up on an 8-byte boundary (Step 8).

**Check yourself:** how big is `struct { char a; int b; char c; }`, and how big if you reorder it to `{ int b; char a; char c; }`?

**Q (my answer to the check): the first is 12, because `char a` takes 4 bytes, `int b` 4, and `char c` 1 plus padding. The reordered one is 6 plus padding?**

12 is right, but for a slightly different reason. A `char` always takes **1 byte**. The other 3 bytes after it are padding, there so `b` can start at offset 4:

```text
struct { char a; int b; char c; }
offset: 0   1   2   3   4   5   6   7   8   9  10  11
       [a][· · ·      ][b  b  b  b    ][c][· · ·     ]   = 12
        1   3 padding    4 (starts at 4)  1  3 padding
```

The reordered one uses 6 bytes of real data, but its size is **8**, not 6:

```text
struct { int b; char a; char c; }
offset: 0   1   2   3   4   5   6   7
       [b  b  b  b   ][a][c][· ·  ]   = 8
```

Why not stop at 6? Think of an **array** of these structs. If each one were 6 bytes, the second element would start at offset 6, and its `int b` would sit at address 6, which isn't a multiple of 4: misaligned. So the compiler rounds a struct's size up to a multiple of its **largest field's alignment** (4 here). That way every element in an array starts aligned.

| Layout | Real data | Padding | Size |
| --- | --- | --- | --- |
| `char, int, char` | 6 | 6 | 12 |
| `int, char, char` | 6 | 2 | 8 |

Same fields, **a third smaller**. Across millions of objects, field order alone is real memory.

### Step 7: Redis's `robj` and `sds`, byte by byte

Everything from Steps 1–6 comes together here.

**The object header, `robj`** (from Redis's `server.h`):

```c
typedef struct redisObject {
    unsigned type:4;
    unsigned encoding:4;
    unsigned lru:24;
    int refcount;
    void *ptr;
} robj;
```

| Field | Size | What it's for |
| --- | --- | --- |
| `type` | 4 bits | string, list, hash, set, zset. Checked by commands (`WRONGTYPE`) |
| `encoding` | 4 bits | `int`, `embstr`, `raw`... Our `TypeEncoding` byte is these two fields together |
| `lru` | 24 bits | When the key was last touched. Used by LRU eviction (a later lesson) |
| `refcount` | 4 bytes | How many places point to this object. Freed when it drops to 0 |
| `ptr` | 8 bytes | A pointer to the value (or, for `int`, the value itself) |

4 + 4 + 8 = **16 bytes**, and the pointer starts at offset 8, so zero padding (Step 6).

**The string header, `sds`** ("simple dynamic string"):

```c
struct __attribute__((packed)) sdshdr8 {
    uint8_t len;
    uint8_t alloc;
    unsigned char flags;
    char buf[];
};
```

- `len`: how many bytes the string has. That's why `STRLEN` is instant and strings can contain `\0` (binary safe, Lesson 11).
- `alloc`: how many bytes are reserved, so appends can often grow in place.
- `flags`: which header size this is. `sdshdr8` stores lengths in 1 byte (up to 255). Longer strings use `sdshdr16`, `32` or `64`, which have bigger headers.
- `buf`: the text, followed by a `\0`, so plain C string functions still work on it.
- `packed`: no padding, so the header is exactly 3 bytes.

A neat trick: an `sds` pointer points at `buf`, the text itself, not at the header. Redis finds the header by stepping backwards: `flags` is always the byte just before the text.

**An `embstr` with 44 characters, every byte accounted for:**

```text
offset: 0             4           8            16   17     18     19               63
        [type|enc|lru][refcount  ][    ptr     ][len][alloc][flags][ text: 44 bytes ][\0]
        └──────────── robj: 16 bytes ──────────┘└───── sds: 3 ────┘└────── 44 ──────┘ 1
                                     ptr ───────────────────────────► offset 19
total: 16 + 3 + 44 + 1 = 64 = one size class = one cache line
```

**What `SET k <value>` does in real Redis:**

1. The value arrives as bytes (Lesson 2).
2. If it's a clean integer, Redis uses `int`. Otherwise, if it's ≤ 44 bytes, it calls `createEmbeddedStringObject`: **one** `malloc` of 16 + 3 + len + 1 bytes, which fills in both headers.
3. Otherwise it calls `createRawStringObject`: one `malloc` for the `robj`, and a **second** for the `sds`.

**The `int` encoding is even cheaper:** there's no string at all. The number is stored *directly in the 8-byte `ptr` field*, so a 64-bit number fits exactly where an address would go. `SET counter 100` allocates just the 16-byte header.

It goes further: Redis keeps **shared integer objects for 0 to 9999**, made once at startup. `SET a 5` and `SET b 5` can both point at the same object, and `refcount` counts the sharers. (Redis skips this when eviction is based on LRU/LFU, because each key then needs its own `lru` field.)

**Check yourself:** in real Redis, how many bytes are allocated for each of these values?

- `SET greeting hello`
- `SET bio <60 characters>`
- `SET age 30`

**Q: I don't get it. Can you explain it more simply: what is the whole object, and why does each offset start where it does?**

Think of an `embstr` as **one row of 64 numbered seats**, seat 0 to seat 63. Each seat holds one byte. An **offset** is just a seat number: how many bytes from the start of the row.

Let's fill the row for `SET greeting hello`, one group at a time. Each group sits down **right after the one before it**, so the offsets are just a running total.

**Seats 0–15: the ID card (16 bytes).** Every Redis value starts with this, whatever it holds. It answers four questions:

| Seats | Question | For `hello` |
| --- | --- | --- |
| 0–3 | What is it, how is it stored, when was it last used? | string, embstr, a timestamp |
| 4–7 | How many places use me? | 1 |
| 8–15 | Where is my actual data? | "at seat 19" |

Why does the "where" start at seat 8? It's an 8-byte address, and Step 6 says an 8-byte value must start on a multiple of 8. The first two answers take exactly 4 + 4 = 8 seats, so seat 8 is free and aligned. Nothing is wasted.

**Seats 16–18: the string's sticky note (3 bytes).** Before the text, the string writes a tiny note:

| Seat | Says | For `hello` |
| --- | --- | --- |
| 16 | How long am I? | 5 |
| 17 | How much room do I have? | 5 |
| 18 | Which kind of note is this? | "small" |

It starts at 16 because the ID card ended at 15. These are 1-byte values, and 1-byte values can sit anywhere, so there's no gap.

**Seats 19–23: the text itself.** `h e l l o` starts at 16 + 3 = **19**. That's the seat the ID card's "where" points to.

**Seat 24: the end marker.** One zero byte, so old C code knows where the text stops.

```text
seat:  0 ─────── 7 8 ────── 15 16 17 18 19 ── 23 24
      [ what+uses ][  where   ][5 ][5 ][s ][hello][0]
       └── ID card: 16 ───────┘└ note: 3 ┘ text  end
                        └─ "where" points at seat 19 ─┘
used: 25 seats → jemalloc rounds up to a 32-seat row
```

**Why build it this way?** Everything Redis needs about this value is in one small row, so:

- one `malloc` creates it (Step 3),
- it fits one size class (Step 4),
- one trip to memory reads all of it (Step 5).

**And the 44?** Make the text longer and the row fills up. The ID card (16) + note (3) + end marker (1) always take 20 seats. The biggest row Redis wants is 64 seats. So the text gets at most 64 − 20 = **44** seats. One letter more and it no longer fits, so Redis splits it into two separate rows: that's `raw`.

**Q: What exactly *is* embstr? We keep saying it. What should come to mind when I hear it?**

**embstr = "embedded string".** The text is *embedded*, built right into the same memory block as the object's ID card. That's the whole idea.

Picture three ways to hand someone a value:

| Encoding | Picture | What's actually in memory |
| --- | --- | --- |
| `int` | A card with the answer **written on it**: "42" | Just the ID card. The number sits in the "where" slot itself |
| `embstr` | A lunchbox with the **food packed inside** | ID card + text in **one** block |
| `raw` | A lunchbox with a note: "food is in the fridge" | ID card in one block, pointing to the text in **another** block |

So when you hear **embstr**, think: *short text, packed inside its own object, one piece of memory*. And **raw** means *long text, kept somewhere else, two pieces of memory*.

Same string type, and the user can't tell the difference. Only the packing changes.

**Step 7 again, with the lunchbox picture in mind**

Every Redis value is made of up to three parts. Here are their plain names next to the real C names:

| Plain name | Real name | Size | What it holds |
| --- | --- | --- | --- |
| **ID card** | `robj` | 16 bytes, always | What it is (type), how it's packed (encoding), last used (lru), how many users (refcount), where the data is (ptr) |
| **Sticky note** | `sds` header | 3 bytes | The text's length, its room, which kind of note |
| **The food** | the text | any size | The actual bytes, plus one `\0` at the end |

The encoding just decides **how these parts are packed**. Here's each case, using seats (bytes) from earlier.

**`SET age 30` → int: answer written on the card**

```text
one block, 16 seats
[ what+uses (0–7) | where = 30 (8–15) ]
```

There's no note and no food. The "where" slot holds the number 30 itself instead of an address. Cost: **16 bytes, one block**. And since 30 is under 10,000, Redis can even reuse a shared card that already exists.

**`SET greeting hello` → embstr: food packed inside the lunchbox**

```text
one block, 25 seats used → 32-seat slot
[ ID card (0–15) ][ note (16–18) ][ hello (19–23) ][\0 (24)]
        where ──────────────────────► 19
```

The card, the note and the food all sit in one block, and "where" points a few seats ahead, inside the same box. Cost: **one block, one trip to memory**.

**`SET bio <60 characters>` → raw: the note says "food's in the fridge"**

This one you'll draw yourself (see the check below). The hint: 60 is more than 44, so the food doesn't fit in the lunchbox.

**Why the offsets are what they are:** each part sits **right after** the one before it, so each offset is a running total: card at 0, note at 16, text at 16 + 3 = 19. The only rule bending this is alignment (Step 6): the 8-byte "where" must start on a multiple of 8, and it lands on seat 8 exactly, because the first 8 seats are already full.

**Why 44, one last time:** card (16) + note (3) + end marker (1) = 20 seats that are always there. The lunchbox Redis wants is 64 seats, the size class and cache line from Steps 4 and 5. 64 − 20 = **44 seats of food**.

**Check yourself:** draw `SET bio <60 characters>` as `raw`. How many blocks are there, what's in each one, and roughly how many bytes in total?

**Q (my answer to the check): the 16-byte card is always there, plus the 3-byte note, so 19 for sure. The first 8 bytes say what kind of data it is, the next 8 say where it is. For int the number sits in those 8 bytes; for embstr the pointer says "from here to there is the string"; for raw the pointer leads somewhere else, so maybe 19 boxes?**

Mostly right. The big idea is exactly it: **the last 8 bytes of the card are "where", and the encoding decides what goes in them.** Three refinements:

1. **The card (16) is always there. The note (3) isn't.** The note belongs to the *string*, so `int` has no note at all: just the 16-byte card. Only `embstr` and `raw` have the 3-byte note.
2. **The first 8 bytes are "what it is + who uses it":** type, encoding and last-used time (4 bytes), plus the refcount (4 bytes).
3. **For embstr, the pointer only says where the text *starts*.** How far it goes ("to there") comes from the note's length field. A pointer is one address, never a range.

**The raw drawing for `SET bio <60 characters>`:** two separate blocks, not 19 boxes.

```text
block 1: the ID card (16 bytes → 16-byte class)
[ what+uses (0–7) | where (8–15) ]
                     │
                     │  points to a different place in memory
                     ▼
block 2: the string (3 + 60 + 1 = 64 bytes → 64-byte class)
[ note (0–2) ][ 60 characters (3–62) ][\0 (63)]
```

| | Blocks | Bytes | Trips to read the value |
| --- | --- | --- | --- |
| `int` (`30`) | 1 | 16 | 1 |
| `embstr` (`hello`) | 1 | 25 → 32 slot | 1 |
| `raw` (60 chars) | 2 | 16 + 64 = 80 | 2 |

The same 20 bytes of overhead (16 + 3 + 1) are there in raw too. They're just split across two blocks, and that's what costs the extra `malloc`, the extra `free`, and the extra trip to memory.

**Q: So 16 for "what and where", plus 3 for the string to point to where it is, makes 19. Where did one more byte go to make 20? And 64 is the chunk jemalloc gives back?**

Yes, 64 is the slot jemalloc hands back (a size class, Step 4). Two small fixes:

- **The 3 bytes don't point anywhere.** The *card's* "where" slot does the pointing. The 3-byte note just describes the text: its length, its room, and which kind of note it is.
- **The missing 1 byte is the end marker:** one zero byte (`\0`) after the last letter. C code reads text until it hits a zero, so Redis always adds one, even though its own code uses the note's length instead.

```text
16 (card)  +  3 (note)  +  text  +  1 (end marker)  ≤  64 (jemalloc slot)
                           text  ≤  64 − 20  =  44
```

### Step 8: How Java stores our value, and why our `embstr` is only a label

In Redis, an `embstr` is **one chunk**: the ID card, the note, the text and the end marker all sit together in one jemalloc slot. In our Java version, `SET greeting naive` creates **three separate objects** on the heap, linked by references.

These numbers are for a 64-bit HotSpot JVM with compressed references (the default when the heap is under 32 GB).

**Rule 1: every Java object has a header.** Before any field, the JVM puts 12 bytes: an 8-byte *mark word* (locking, GC age, hash) and a 4-byte pointer to the object's class. Arrays add 4 more bytes for their length.

**Rule 2: references are 4 bytes, not 8.** With *compressed oops*, the JVM stores references as 4-byte offsets that it multiplies by 8. That's why it can reach 32 GB with 4 bytes: 2^32 × 8.

**Rule 3: every object rounds up to a multiple of 8.** This is the same alignment idea as Step 6. Unlike C, **the JVM picks the field order for you** and packs small fields into the gaps.

**Object 1: our `RedisObject` record (32 bytes)**

| Bytes | Field |
| --- | --- |
| 0–11 | Header |
| 12 | `typeEncoding` (byte) |
| 13–15 | Padding |
| 16–23 | `expiresAtMillis` (long) |
| 24–27 | `value` (reference to the String) |
| 28–31 | Padding |

**Object 2: the `String` (24 bytes)**

| Bytes | Field |
| --- | --- |
| 0–11 | Header |
| 12–15 | `hash` (int, cached) |
| 16–19 | `value` (reference to the byte array) |
| 20 | `coder` (Latin-1 or UTF-16) |
| 21 | `hashIsZero` |
| 22–23 | Padding |

**Object 3: the `byte[]` holding `naive` (24 bytes)**

| Bytes | Field |
| --- | --- |
| 0–11 | Header |
| 12–15 | Array length (5) |
| 16–20 | `n a i v e` |
| 21–23 | Padding |

No end marker: Java stores the length, so it never needs a zero byte. And thanks to *compact strings* (Java 9+), Latin-1 text costs 1 byte per letter, not 2.

**Side by side, for `naive`:**

| | Redis `embstr` | Our Java version |
| --- | --- | --- |
| Pieces | 1 chunk | 3 objects |
| Size | 16 + 3 + 5 + 1 = 25 → 32-byte slot | 32 + 24 + 24 = 80 bytes |
| Hops to read the text | 1 | 3 (record → String → byte[]) |

**So what does our `embstr` mean?** It's only a label. `TypeEncoding` decides `int`, `embstr` or `raw` with the same rules Redis uses, and `OBJECT ENCODING` reports it, but the memory layout is the same for all three. Java can't put one object's bytes *inside* another, so the "one chunk" trick isn't possible here.

The same goes for `int`: Redis writes the number straight into the pointer slot, but we still keep a `String`. A boxed `Long` wouldn't help much, because it's an object too (16 bytes). Java's `Long.valueOf` caches only -128 to 127, a tiny version of Redis's shared integers 0–9999.

**The JVM claws some speed back:**

- **TLAB bump allocation (Step 3):** the three objects are created back-to-back, so they usually land next to each other in memory, often on the same cache line. We get some of `embstr`'s locality by accident.
- **A compacting GC** slides live objects together, so fragmentation (Step 3) doesn't build up the way it can under malloc.
- **Newer JVMs shrink headers.** Compact object headers (JDK 24+, `-XX:+UseCompactObjectHeaders`) cut the header to 8 bytes, and Project Valhalla's value classes aim to let objects be laid out inline, struct-style.

**Why build it this way, then?** Our goal is to learn Redis's *behaviour*: the same rules, the same replies, the same edge cases (44 vs 45, `007`). To copy Redis's *memory layout*, we'd store values as raw `byte[]` or off-heap `ByteBuffer`s, which is a lot more work for a learning project.

**Q: So the gist is that Java takes more memory than C?**

Yes, for **small values**. The extra cost is a fixed amount *per object* (headers, references, padding), not per byte of data:

| Value | Redis | Our Java version |
| --- | --- | --- |
| `naive` (5 bytes) | 32 | 80, about 2.5× |
| 1 MB string | ~1 MB | ~1 MB + 56 bytes, about the same |

Redis holds millions of tiny keys and values, so that per-object cost adds up. That's why real Redis fights for every byte, and why Java caches and databases often move data into raw `byte[]` or off-heap memory.

What Java gets for the extra bytes: no manual `free`, no dangling pointers, and a compacting GC that prevents fragmentation.

**Q: Are random eviction and approximated LRU the same thing, or different?**

They're different answers to the same question: *when memory is full, which key goes?* They also come in this order for a reason:

| | `allkeys-random` | Approximated LRU |
| --- | --- | --- |
| Picks | Any key, at random | The key unused for the longest time, roughly |
| Needs | Nothing extra | A "last used" time on every key: the 24-bit `lru` field from Step 7 |
| How | Grab a random key and delete it | Sample a few random keys, keep the oldest in a small pool, evict from the pool |

Random comes first because it builds the setup both policies need: a setting that chooses the policy, and `INFO` to count keys. LRU then plugs a smarter picker into that same setup.

## Lesson 14: INFO and allkeys-random eviction

Lesson 9 evicted "whatever the `HashMap` iterator gives first". This lesson makes eviction a **policy you choose**, adds the first real policy, `allkeys-random`, and adds `INFO` so you can watch the key count from `redis-cli`.

### Eviction becomes a setting

`Config` now holds three knobs, and `Store` switches on the policy:

| Setting | Value | Meaning |
| --- | --- | --- |
| `KEYS_LIMIT` | 100 | Evict when a new key would go past this |
| `EVICTION_POLICY` | `ALLKEYS_RANDOM` | Which key to throw out (`SIMPLE_FIRST` still exists) |
| `EVICTION_RATIO` | 0.40 | How much to throw out in one go: 40% of the limit |

Approximated LRU (next lesson) will be a third value in the same enum. That's why this commit comes first: it builds the setup, and LRU just plugs into it.

### Evicting in batches

When the 101st key arrives, we don't delete one key. We delete `max(1, 100 × 0.40)` = **40 random keys**, then add the new one. If we evicted one at a time, every new key after the limit would pay for an eviction. Clearing 40 at once buys room for the next 40 writes. This is the same "amortize the work" idea as `ArrayList` growing by 1.5× instead of +1.

The `max(1, …)` matters for tiny limits: 2 × 0.40 = 0.8 rounds down to 0, which would evict nothing and let the store grow past its limit.

Real Redis evicts until memory is back under `maxmemory`, a key at a time, rather than by a fixed ratio. The ratio is DiceDB's simplification.

### Picking a random key, again

Go randomizes map iteration, so DiceDB just loops over the map. Java's `HashMap` order is fixed, so "first" would always pick the same bucket. We already had the answer from Lesson 8: the list-plus-index structure that gives an O(1) random key. It was called `ExpiringKeys`. Now it's renamed **`RandomKeySet`**, and `Store` keeps two of them:

- `allKeys`: every key, for eviction
- `expiringKeys`: keys with a TTL, for active expiry

Every path that removes a key (DEL, passive expiry, active expiry, eviction) goes through one `remove()` method, which updates the map and both sets. One door out means the three can't drift apart.

### INFO

```
> INFO
# Keyspace
db0:keys=71,expires=1,avg_ttl=0
```

It's one bulk string with `\r\n` line breaks inside. Redis's real `INFO` has many sections (server, clients, memory…). We only build `# Keyspace` for now.

- **`keys`** is the map's size. Like Redis, this includes expired keys that haven't been cleaned up yet.
- **`expires`** is the size of `expiringKeys`, so it's real. DiceDB hard-codes 0.
- **`avg_ttl`** stays 0 for now.
- **An empty server prints no `db0` line**, same as Redis.

### Seeing it work

Write 150 keys with a limit of 100. Keys 1–100 fill up. Key 101 evicts 40 (down to 60) and goes in (61). Key 140 brings it to 100 and evicts again. By key 150 there are 70 keys; adding one with a TTL makes `keys=71,expires=1`. `key150` is always there, because the new key is added after eviction. `key1` usually isn't.

### Watching eviction live: Prometheus and Grafana

Our server never talks to Prometheus. A standard tool sits in between and pretends to be a Redis client:

```
myredis :7379 ◀── INFO ── redis_exporter :9121 ◀── scrape every 1s ── Prometheus :9090 ◀── Grafana :3000
```

- **redis_exporter** sends `INFO`, reads `db0:keys=…,expires=…`, and serves it as the `redis_db_keys` and `redis_db_keys_expiring` metrics.
- **Prometheus** pulls (scrapes) those metrics every second and stores them as a time series.
- **Grafana** draws the series as a graph.

On connect, the exporter also sends `CLIENT SETNAME` and `LATENCY LATEST`. We answer with **stubs** (`+OK` and an empty array), just like DiceDB, so it doesn't log errors. It also tries `CONFIG`, `SLOWLOG` and `COMMAND`, but treats those failures as optional.

**The load tool**, `storm.StormSet`, is a Java port of DiceDB's `storm/set`. It opens 5 connections on virtual threads, and each sends `SET k<random> <n>` every 500 ms, so about 10 new keys a second.

**What the graph shows, a sawtooth:**

```
10, 20, … 90, 95, 65, 75, 85, 95, 65, 75, 85, 95, 65 …
```

The count climbs by about 10 a second, hits the limit of 100, drops 40 in one go, and climbs again. You can *see* the batch eviction from this lesson.

**Running it** (Homebrew's `prometheus` and `grafana`; `redis_exporter` isn't in Homebrew, so it's the release binary from GitHub):

```
java -cp target/classes com.myredis.Main
monitoring/run.sh
java -cp target/classes com.myredis.storm.StormSet
```

Then open `http://localhost:3000/d/myredis`. Grafana is provisioned from files: the Prometheus data source and the dashboard are in `monitoring/grafana`, so there's nothing to click through. The first start takes about a minute, because Grafana 13 downloads its Prometheus plugin.

### Decisions

| Decision | Why | DiceDB / Redis does |
| --- | --- | --- |
| Reuse the O(1) random-key set for all keys | Java `HashMap` order isn't random | DiceDB: Go's random map order |
| Evict at least 1 key | A small limit × ratio can round down to 0 | DiceDB: also deletes at least 1, by loop shape |
| `expires` reports the real count | We already track keys with a TTL | DiceDB: always 0 |
| Added `CLIENT` and `LATENCY` stubs | `redis_exporter` sends them on every connect | Same as DiceDB |
| Monitoring is provisioned from files | One script brings up exporter, Prometheus and Grafana with the dashboard ready | DiceDB: README commands, dashboard built by hand |

**Q: Didn't DiceDB also hook this up to Prometheus and Grafana?**

Yes, and that's the real reason this commit adds `INFO`. DiceDB doesn't talk to Prometheus itself. The README runs the standard **`redis_exporter`** pointed at port 7379:

```
DiceDB ◀── INFO, CLIENT, LATENCY… ── redis_exporter ◀── scrape /metrics ── Prometheus ◀── Grafana
```

The exporter believes it's talking to Redis. It sends `INFO` and turns `db0:keys=…` into a `redis_db_keys` metric. It also sends `CLIENT` and `LATENCY`, so DiceDB adds stubs that reply OK or an empty list, just to keep the exporter happy. A small load tool, `storm/set`, then fires random `SET`s from 5 connections, and the graph shows the key count climbing to the limit and dropping by 40% at each eviction: a sawtooth.

We built it too: see "Watching eviction live" in Lesson 14.

## Lesson 15: Approximated LRU

Random eviction is fair but blind: it's just as likely to throw out the key everyone reads every second as a key nobody has touched in a week. **LRU (Least Recently Used)** bets that the past predicts the future: *if a key hasn't been used for a long time, it probably won't be soon.* So evict the key that has gone unused the longest.

### Exact LRU, and why Redis doesn't use it

The textbook version is a **hash map plus a doubly linked list** (LeetCode 146):

```
most recent ◀── [k7] ⇄ [k2] ⇄ [k9] ⇄ [k4] ──▶ least recent (evict this)
```

- Every **read or write** unlinks the key and moves it to the front.
- Evicting means taking the key at the back. Everything is O(1).

It's perfect, but it costs Redis in two ways:

| Cost | Why it hurts |
| --- | --- |
| **Memory:** 2 extra pointers per key, 16 bytes | Step 7: a whole `robj` is only 16 bytes. This would double the bookkeeping for millions of small keys |
| **Speed:** every `GET` becomes a write that re-links list nodes | Step 5: the nodes are scattered on the heap, so each move is pointer chasing and cache misses, on the hottest path there is |

### Redis's trick: sample, don't track

**1. Stamp, don't link.** Every key remembers *when* it was last used: the 24-bit `lru` field inside `robj` (Step 7). It's free, because those bits were already there. Each access just overwrites the stamp. No list, no pointers.

24 bits in seconds is about 194 days before the clock wraps around. Idle time is computed with that wrap in mind: if now < stamp, idle = (max − stamp) + now.

**2. Sample at eviction time.** When memory is full, pick **5 random keys** (`maxmemory-samples`) and look at their stamps. The one idle the longest is the candidate.

**3. Keep a pool of the best candidates.** Redis keeps an **eviction pool of 16 keys**, sorted by idle time. Each eviction adds that round's samples to the pool. Old, good candidates stay there until something idler pushes them out. So the pool remembers across rounds, and each eviction is effectively choosing from far more than 5 keys.

**4. Evict from the idle end of the pool.**

### How good is "approximate"?

Redis's own docs compare it to true LRU. With 5 samples it's close; with 10 it's almost the same. The keys it gets wrong are ones that were *almost* the oldest anyway, which barely matters for a cache. In return: zero extra memory per key, and reads only write a timestamp.

The big idea is the same one as active expiry (Lesson 8): **a random sample is a cheap, good-enough estimate of the whole.**

### In DiceDB (a37c5f2)

- `Obj` gets a `LastAccessedAt uint32` holding the clock in seconds, masked to 24 bits. Go has no bitfields, so it uses a full 32-bit field.
- Creating or reading a key stamps it.
- On eviction, 5 keys go into a pool (max 16) kept sorted by idle time. Up to 40% of the limit is then popped from the pool and deleted.

**Q: Where does this 24-bit number come from? I thought it was 16 for what and where, 3 for the length and timestamp, and 1 for the end character.**

Two mix-ups. First, those numbers are **bytes**, not bits: a 16-byte card, a 3-byte note, a 1-byte end marker. One byte = 8 bits. Second, the timestamp isn't in the 3-byte note. The note only holds the length, the room and the note type.

The 24 bits live **inside the ID card**, in its first 4 bytes (seats 0–3, "what is it, how is it stored, when was it last used?"):

```
seats 0–3 = 32 bits
┌──────┬──────────┬──────────────────────────────┐
│ type │ encoding │ lru: last used, 24 bits      │
│ 4    │ 4        │ 24                           │
└──────┴──────────┴──────────────────────────────┘
```

**Why 24?** It's what's left over. Type and encoding take 4 bits each (Lesson 13: we packed them into one byte the same way). Redis wanted that first group to be exactly 32 bits, because 32 bits + the 4-byte `refcount` = 8 bytes, so the 8-byte pointer starts on seat 8 with no padding (Step 6). 32 − 4 − 4 = 24.

**Is 24 bits enough?** 2²⁴ = 16,777,216. Counted in seconds, that's about 194 days before the clock wraps back to 0. For "which of these keys is idlest", that's plenty. A full 64-bit timestamp would have made `robj` 4 bytes bigger, and that's paid on every key.

**Q: Just tell me what's stored where for `hello`. Is it 16 bytes for "what it is", 8 more for "where", 3 for the length, 1 for the end, and 44 left for data?**

Almost. The one fix: the 8-byte "where" is **inside** the 16-byte card, not added on top of it. And everything here is in **bytes**. A bit is one tiny on/off switch inside a byte (8 per byte), and only seats 0–3 get sliced that finely.

Every field, seat by seat, for `SET greeting hello`:

| Seats | Size | Field | Holds for `hello` |
| --- | --- | --- | --- |
| 0 | 1 byte | `type` (4 bits) + `encoding` (4 bits) | string, embstr |
| 1–3 | 3 bytes = 24 bits | `lru` | when it was last used |
| 4–7 | 4 bytes | `refcount` | 1 |
| 8–15 | 8 bytes | `ptr` ("where") | address of seat 19 |
| 16 | 1 byte | `len` | 5 |
| 17 | 1 byte | `alloc` | 5 |
| 18 | 1 byte | `flags` | "small note" |
| 19–23 | 5 bytes | the text | `h e l l o` |
| 24 | 1 byte | end marker | `\0` |

- Seats 0–15 are the **card** (`robj`, 16 bytes). The timestamp is **seats 1–3**, the 24 bits.
- Seats 16–18 are the **note** (`sdshdr8`, 3 bytes).
- Seats 19 onward are the **text**, then the end marker.

`hello` uses 25 seats, so jemalloc hands back its **32-byte** slot, and seats 25–31 sit empty. **64 is the biggest slot an embstr may use:** 16 + 3 + 44 + 1 = 64. Text of 45 bytes or more would need a bigger slot, so it becomes `raw`.

**Q: What is the reference count? Is it the pointer? And are seats 8–15, the "where", the exact address?**

Seats 8–15: **yes**, that's the real memory address, a plain number like `0x7f3a2c001013`. For an `embstr` it points at seat 19 of its *own* chunk, right after the note. For `raw` it points at a separate chunk somewhere else.

`refcount` (seats 4–7) is **not** a pointer. It's a plain counter: **how many places are using this object right now.**

- `SET greeting hello` → the database holds the object → refcount **1**.
- A command that's working with the value can hold it too → **2** for a moment, then back to **1**.
- `DEL greeting` → the database lets go → **0** → nobody needs it, so Redis frees the memory.

Each holder adds 1 when it starts using the object and subtracts 1 when it's done. **The last one out frees the memory.** C has no garbage collector, so this is how Redis knows when it's safe to call `free`.

The shared integers 0–9999 (Step 7) are where this pays off: thousands of keys holding `5` all point at **one** object for `5`, instead of each getting its own copy. Redis marks those objects with a special "never free" refcount.

In our Java version, the garbage collector does this job, so `RedisObject` has no refcount.

**Q: How does *our* RedisObject look, and how are its bytes divided?**

Our `SET greeting hello` makes **three objects** on the Java heap (Step 8). Each one starts with a 12-byte header and rounds up to a multiple of 8:

**1. `RedisObject`, 32 bytes**, our version of the card:

| Bytes | Size | Field | Holds |
| --- | --- | --- | --- |
| 0–7 | 8 | mark word (header) | lock and GC bookkeeping, the hash |
| 8–11 | 4 | class pointer (header) | "I'm a RedisObject" |
| 12 | 1 | `typeEncoding` | string + embstr, packed like Redis's seat 0 |
| 13–15 | 3 | padding | empty |
| 16–23 | 8 | `expiresAtMillis` | the deadline, or −1 |
| 24–27 | 4 | `value` | where the String is (compressed reference) |
| 28–31 | 4 | padding | empty |

This is the real layout, printed by JOL (Java Object Layout) on JDK 21:

```
$ java -Djol.magicFieldOffset=true -jar jol-cli.jar internals -cp target/classes com.myredis.core.RedisObject
OFF  SZ   TYPE              DESCRIPTION
  0   8                     (object header: mark)
  8   4                     (object header: class)
 12   1   byte              RedisObject.typeEncoding
 13   3                     (alignment/padding gap)
 16   8   long              RedisObject.expiresAtMillis
 24   4   java.lang.String  RedisObject.value
 28   4                     (object alignment gap)
Instance size: 32 bytes
```

The JVM put the 1-byte field into the gap right after the header, and the `long` on 16 (a multiple of 8). Nothing in our source says any of this: `RedisObject` is just a one-line record, and the JVM picks the layout. (Records need `-Djol.magicFieldOffset=true`, because the JDK refuses to report record field offsets the normal way.)

**2. `String`, 24 bytes:** header (0–11), cached `hash` (12–15), where the bytes are (16–19), `coder` (20), `hashIsZero` (21), padding (22–23).

**3. `byte[]`, 24 bytes:** header (0–11), length 5 (12–15), `h e l l o` (16–20), padding (21–23).

That's 80 bytes total, against Redis's one 32-byte chunk.

**Compared with Redis's card:**

| Redis `robj` | Ours |
| --- | --- |
| type + encoding (1 byte) | `typeEncoding` ✓ |
| `lru`, 24 bits | **missing**: next lesson adds it |
| `refcount` | not needed, the GC does it |
| `ptr` (8 bytes) | `value` (4 bytes, compressed) |
| no expiry here (Redis keeps a separate expires table) | `expiresAtMillis` |

**A nice surprise for the LRU lesson:** a 4-byte `int` for "last used" fits exactly in the 4-byte gap at 28–31. So `RedisObject` **stays 32 bytes**, and the field costs us nothing, just like Redis's 24 bits.

### Building it

**1. `RedisObject` gets a "last used" stamp.** A Java record can't have a field that changes, and the stamp changes on every read. So `RedisObject` became a small final class with the same accessors, plus a mutable `int lastAccessedStamp`. Creating a new object on every `GET` just to update a timestamp would be garbage on the hottest path.

JOL confirms it costs nothing. The JVM put the new `int` in the gap right after the header, and the object stays **32 bytes**:

```
 12   4   int     RedisObject.lastAccessedStamp
 16   8   long    RedisObject.expiresAtMillis
 24   1   byte    RedisObject.typeEncoding
 25   3           (padding)
 28   4   String  RedisObject.value
Instance size: 32 bytes
```

**2. `LruClock`, the 24-bit clock.** `stamp(millis)` = seconds, masked to 24 bits (`& 0xFFFFFF`). `idleSeconds(now, stamp)` handles the wrap: if `now < stamp`, the clock went around, so idle = `(MAX − stamp) + now + 1`. Redis's version leaves off the `+ 1` and is one second short across the wrap, which doesn't matter at this precision.

**3. Who stamps.** `Store.put` stamps new objects. `Store.get` stamps every read. A new `Store.peek` reads *without* stamping, and it's used by `TTL`, `OBJECT`, and `DEL`. Like Redis's `LOOKUP_NOTOUCH`: looking at a key's metadata shouldn't make it look "recently used".

**4. `EvictionPool`, 16 candidates sorted by idle time.**

- `offer(key, stamp, now)`: skip if the key is already there. If the pool is full and this key is less idle than the *least* idle one, skip it. Otherwise insert it in sorted order and drop the least idle if over 16.
- `popIdlest()` takes from the idle end.
- `forget(key)` runs whenever a key is read, overwritten or removed, so the pool never offers a stale or deleted candidate.

It stores each candidate's *stamp*, not its idle time. Idle is computed with one `now` for every comparison, so old entries and new samples are always compared fairly.

**5. The eviction loop** (`ALLKEYS_LRU`, now the default):

```
repeat 40 times (40% of the limit):
    sample 5 random keys into the pool  (all keys, if there are ≤ 5)
    pop the idlest, delete it
```

That's Redis's shape: one sampling round per evicted key, with the pool carrying good candidates over between rounds. DiceDB samples only once per batch, so its pool runs dry after a few keys.

**6. `OBJECT IDLETIME key`** replies with how many seconds since the key was last read or written. It's the easiest way to watch the stamps from `redis-cli`.

### Seeing it work

Set `key1`…`key100`, wait 3 seconds, `GET key1`…`key10`, then add one more key to trigger eviction:

```
OBJECT IDLETIME key1   → 0
OBJECT IDLETIME key50  → 3
INFO                   → db0:keys=61
hot keys alive: 10/10
```

40 keys went, and none of them were the 10 we'd just read. With random eviction, each hot key would have had a 40% chance of going.

### Decisions

| Decision | Why | DiceDB / Redis does |
| --- | --- | --- |
| `RedisObject` is a class with a mutable stamp | Reads update it in place; no new object per `GET` | Redis: writes `robj->lru` in place |
| `peek` doesn't touch the stamp | `TTL` / `OBJECT` / `DEL` aren't "uses" | Redis: `LOOKUP_NOTOUCH` |
| Sample 5 + pool of 16, one round per eviction | Pool keeps good candidates between rounds | Same as Redis. DiceDB: one sample per batch |
| Pool forgets a key when it's read or removed | No stale or deleted candidates | Redis: checks the key still exists at pop time |
| Added `OBJECT IDLETIME` | See LRU working from `redis-cli` | Same as Redis |
| Expiry stays inside `RedisObject` | Already works; no need to move it | DiceDB moves it to a separate `expires` map, like Redis |

## Lesson 16: Graceful shutdown

Until now, Ctrl+C killed the server on the spot. Everything written since the last `BGREWRITEAOF` was lost, and a command in the middle of running could be cut off. **Graceful shutdown** means: when asked to stop, finish the command you're on, save everything, close the clients politely, *then* exit.

### Signals: how the OS asks a process to stop

| Signal | Sent by | Default |
| --- | --- | --- |
| `SIGINT` | Ctrl+C in the terminal | Die immediately |
| `SIGTERM` | `kill <pid>`, Docker, Kubernetes, systemd | Die immediately |
| `SIGKILL` | `kill -9` | Die, and it **can't** be caught. No graceful anything |

A program can catch the first two and run its own code instead. Java exposes this as a **shutdown hook**: a thread you register with `Runtime.addShutdownHook`. On SIGINT or SIGTERM, the JVM starts that thread.

### The trap: two threads, one store

The hook runs on **a different thread**. Our whole design (Lesson 5) is that *only the event loop thread touches the store*, which is why we need no locks. If the hook saved the AOF directly, it could read the `HashMap` while the event loop was halfway through a `SET`. That's a torn, inconsistent snapshot.

DiceDB handles this with an atomic status flag (`WAITING` / `BUSY` / `SHUTTING_DOWN`). The signal handler spins while the engine is `BUSY`, then saves from the signal goroutine.

We do what **real Redis** does instead: the signal handler doesn't do the work, it just **raises a flag**. Redis's handler sets `shutdown_asap = 1`, and the next tick of the event loop sees it and shuts down from the main thread.

```
shutdown hook thread                event loop thread
────────────────────                ─────────────────
SIGTERM arrives
shutdownRequested = true  ───────▶  (finishes the command it's on)
selector.wakeup()         ───────▶  select() returns at once
stopped.await(30 s)                 while (!shutdownRequested) → exits
        ⋮                           save AOF, close every client
        ⋮                  ◀─────── stopped.countDown()
hook returns → JVM exits
```

- **`volatile boolean shutdownRequested`:** `volatile` makes sure the event loop thread *sees* the hook thread's write. Without it, the loop could keep reading a cached `false` forever.
- **`selector.wakeup()`:** the loop may be asleep inside `select()` waiting for traffic. Wakeup makes `select()` return right away, so we don't wait for the next 100 ms tick or the next client.
- **`CountDownLatch stopped`:** the hook must not return early, because the JVM exits as soon as every hook has returned. The latch lets the hook wait until the loop says "done". It waits at most 30 s, so a stuck loop can't block exit forever.
- **Only one thread ever touches the store**, so there are no locks and no torn snapshots.

### "Finish the current command" comes for free

The event loop is single-threaded, so it only checks the flag **between** commands. Whatever it's running when the signal arrives runs to the end, and its reply is sent. There's no special `BUSY` state to track.

To *see* that, we added **`DEBUG SLEEP <seconds>`** (a real Redis command; DiceDB adds a plain `SLEEP`). It blocks the event loop on purpose:

```
$ redis-cli DEBUG SLEEP 3      # in one terminal
$ kill <pid>                   # 0.5 s later, in another

sleep reply: OK after 3s
Shutting down: saving keys to the AOF
Client disconnected (concurrent clients: 0)
Saved 2 keys. Bye!
```

The server waited the full 3 s, answered `OK`, and only then saved and exited. On restart: `Loaded 2 keys from the AOF`, `GET name` → `sumanyu`, and the TTL was still counting down (`295`), thanks to `PXAT` from Lesson 12.

### Things that surprised us

- **A background job ignores Ctrl+C.** When a script starts `java … &`, the shell sets SIGINT to "ignore" for that job, and the JVM keeps the setting, so our first test hung. Ctrl+C in a real terminal works fine. In scripts, use `kill` (SIGTERM).
- **Exit code 143** = 128 + 15 (SIGTERM). That's the JVM's normal code after a signal-triggered shutdown, not a crash.
- **`kill -9` still loses data.** Nothing can catch SIGKILL. Real Redis handles that with an AOF that's written *on every command* (`appendfsync`), not only at shutdown.

### Decisions

| Decision | Why | DiceDB / Redis does |
| --- | --- | --- |
| The hook only sets a flag; the event loop saves | Only one thread ever touches the store | Redis: same (`shutdown_asap`). DiceDB: spin-waits on an atomic status, then saves from the signal goroutine |
| `selector.wakeup()` after setting the flag | Don't wait for the next tick to notice | Redis: the next `serverCron` tick notices |
| The hook waits on a latch, up to 30 s | The JVM exits when the hooks return | Redis: `shutdown-timeout` (10 s default) for replicas |
| `DEBUG SLEEP`, not `SLEEP` | That's the real Redis command | DiceDB: custom `SLEEP` |

## Lesson 17: Transactions (MULTI / EXEC / DISCARD)

A transaction lets one client bundle several commands so they run **together, with nobody else's commands in between**:

```
> MULTI          → OK
> SET balance 100 → QUEUED
> INCR balance    → QUEUED
> EXEC            → 1) OK
                    2) (integer) 101
```

- **`MULTI`** switches this connection into queuing mode.
- Each command after it is **checked and queued**, not run. The reply is `+QUEUED`.
- **`EXEC`** runs the whole queue back to back and replies with **one array** holding every result.
- **`DISCARD`** throws the queue away.

### Why it's isolated for free

`EXEC` runs every queued command inside one call, on the one event loop thread (Lesson 5). No other client's command can run until the whole batch is done, so there are no locks and nothing to coordinate. In the live test, a second `redis-cli` doing `GET balance` while the first was still queuing got `(nil)`: nothing had run yet.

### Per-connection state

Until now, the only per-client state was the `QueryBuffer` (Lesson 10). A transaction belongs to **one connection**, so the selector key's attachment became a small record:

```java
record Connection(QueryBuffer buffer, Transaction transaction)
```

`Transaction` holds three things: `active` (are we inside MULTI?), `aborted` (did a queuing mistake happen?), and the queued commands. When a client disconnects, its `Connection` is dropped, and an unfinished transaction goes with it.

### Two kinds of errors, two behaviours

| When | Example | What happens |
| --- | --- | --- |
| **While queuing** | Unknown command, or wrong number of arguments | The error is returned right away, the transaction is marked aborted, and `EXEC` replies `-EXECABORT Transaction discarded because of previous errors.` **Nothing runs.** |
| **While running** | `INCR` on `"hello"` | That one reply in the array is an error. **The other commands still run.** |

**There's no rollback.** Redis says so on purpose: a runtime error in a transaction is a programming bug (wrong type), and supporting rollback would cost speed and simplicity on every write.

To catch queuing mistakes, we need to know a command's argument count *without running it*. Real Redis has a **command table** with each command's **arity**, and we added a tiny one (`CommandTable`). Arity counts the command name too: `GET` is `2` (exactly 2 words), and `SET` is `-3` (at least 3). A negative number means "at least".

### Edge cases (copied from Redis)

- `EXEC` / `DISCARD` without `MULTI` → `ERR EXEC without MULTI` / `ERR DISCARD without MULTI`
- `MULTI` inside `MULTI` → `ERR MULTI calls can not be nested`. The transaction stays open.
- An empty `MULTI` then `EXEC` → `*0` (an empty array)

### Not yet: WATCH

Transactions alone can't do "read a value, decide, then write". The read happens *before* `MULTI`, and another client can change the key in between. Redis solves this with **`WATCH`**, optimistic locking: if a watched key changes before `EXEC`, the whole transaction is cancelled and the client retries. That's a later lesson.

### Decisions

| Decision | Why | DiceDB / Redis does |
| --- | --- | --- |
| Queue-time checks via a command table | Catch typos before anything runs | Same as Redis. DiceDB: queues anything |
| `EXECABORT` after a queuing error | A half-valid batch should never run | Same as Redis. DiceDB: not handled |
| No rollback on runtime errors | Match Redis semantics | Same as Redis and DiceDB |
| `Connection` record as the selector attachment | Per-client buffer + transaction in one place | DiceDB: a `Client` struct with `cqueue` and `isTxn` |

## Lesson 18: Lists, listpack and quicklist

From here on we leave DiceDB's commit history: its next commits are a background AOF thread and cleanup. Lists are our own step, modelled directly on Redis 7.

Commands: `LPUSH` / `RPUSH key v [v …]` (reply: new length), `LPOP` / `RPOP key [count]`, `LLEN`, `LRANGE key start stop` (negative indexes count from the end). The key disappears when its list becomes empty.

### Why not just a linked list?

A textbook linked list costs **two 8-byte pointers per element**, plus a separate heap block for every node. For a list of short items like `"plan"`, `"ship"` or `"42"`, the bookkeeping is bigger than the data, and walking it is pointer chasing with cache misses (Step 5).

Redis's answer: put small lists in **one contiguous byte array**, with no pointers at all.

| Redis version | Small lists | Big lists |
| --- | --- | --- |
| < 3.2 | **ziplist** | linked list |
| 3.2 – 6.x | quicklist (a linked list of ziplists) | quicklist |
| 7.0+ | **listpack** | **quicklist of listpacks** |

### The listpack layout

```
[ total bytes : 4 ][ count : 2 ][ entry ][ entry ] … [ 0xFF ]
                                  entry = [ encoding + data ][ backlen ]
```

- **Header (6 bytes, little-endian):** the total size, so Redis can append without walking, and the element count.
- **Each entry** starts with an **encoding byte** whose top bits say what follows:

| First byte | Meaning | Total size |
| --- | --- | --- |
| `0xxxxxxx` | integer 0–127, stored *in* the byte | 1 |
| `10xxxxxx` | string up to 63 bytes, length in the low 6 bits | 1 + len |
| `110xxxxx` + 1 byte | 13-bit integer (−4096…4095) | 2 |
| `1110xxxx` + 1 byte | string up to 4095 bytes | 2 + len |
| `0xF1` / `F2` / `F3` / `F4` | 16 / 24 / 32 / 64-bit integer | 3 / 4 / 5 / 9 |
| `0xF0` + 4 bytes | string of any length | 5 + len |
| `0xFF` | end of the listpack | 1 |

Numbers are stored as numbers when the text round-trips exactly (the same `isCanonicalLong` rule as the `int` string encoding in Lesson 13): `"100"` takes **1 byte** instead of 3 characters, and `"007"` stays a string.

- **`backlen`** is the size of `encoding + data`, written **at the end** of the entry so the list can be walked **backwards**: from the end byte, read the backlen, jump back that far, repeat. It's 1–5 bytes, 7 bits per byte. The high bit means "more bytes to the left", so it's read right to left.

Our test pins the exact bytes for `RPUSH k 5 hi`:

```
0D 00 00 00  02 00   05 01   82 68 69 03   FF
total = 13   count=2  "5"     "hi"          end
                     │  └ backlen 1  │        └ backlen 3
                     └ 7-bit int 5   └ 6-bit string, length 2
```

### Ziplist vs listpack: the cascade update

The **ziplist** stored each entry's *previous* entry's length (`prevlen`), as 1 byte if under 254, else 5 bytes. Grow one entry past 253 bytes, and the next entry's `prevlen` must grow from 1 to 5 bytes, which can push *that* entry past 253, and so on. One insert could rewrite the entire list: the **cascade update**.

The cascade, step by step. Every entry starts at **250 bytes**, with its `prevlen` field taking 1 byte (because 250 < 254):

```
ziplist entry = [ prevlen ][ encoding ][ data ]
                  1 byte if previous entry < 254 bytes, else 5 bytes

BEFORE   ┌──────────┐┌──────────┐┌──────────┐┌──────────┐
         │ A  250 B ││ B  250 B ││ C  250 B ││ D  250 B │
         │ prev:1 B ││ prev:1 B ││ prev:1 B ││ prev:1 B │
         └──────────┘└──────────┘└──────────┘└──────────┘

INSERT a 300 B entry X at the head:

step 1   ┌────┐┌──────────┐
         │ X  ││ A  254 B │  A's prevlen must hold 300 → 1 B becomes 5 B, so A grows to 254 B
         │300B││ prev:5 B │
         └────┘└──────────┘
step 2               └──▶ ┌──────────┐
                          │ B  254 B │  A is now 254 B (≥ 254) → B's prevlen becomes 5 B
                          └──────────┘
step 3                         └──▶ ┌──────────┐
                                    │ C  254 B │  …and C, and D, all the way down
                                    └──────────┘

AFTER    one insert → every entry moved and rewritten → O(n) reallocs, worst case O(n²)
```

The listpack fixes it by flipping where the length lives:

```
ziplist entry   [ prevlen ][ encoding + data ]      length of my NEIGHBOUR → neighbours are coupled
listpack entry  [ encoding + data ][ backlen ]      length of MYSELF       → entries are independent
```

**Listpack** stores each entry's *own* length (`backlen`) instead, so changing one entry never touches its neighbours. That's the whole reason Redis 7 replaced ziplist.

### Quicklist: the best of both

One giant listpack would make every insert at the head shift megabytes. So past a size limit (`list-max-listpack-size`, default **−2 = 8 KB**), Redis switches to a **quicklist**: a doubly linked list where **each node is a listpack** of at most 8 KB.

```
head ⇄ [listpack ≤ 8 KB] ⇄ [listpack ≤ 8 KB] ⇄ [listpack ≤ 8 KB] ⇄ tail
```

- The pointer overhead is paid **per node**, not per element.
- Pushes go to the head or tail node, or to a fresh node when it's full.
- Converting is cheap: the existing listpack becomes the quicklist's first node.
- When a quicklist shrinks to one node under **half** the limit, it converts back to a plain listpack. That gap stops it flip-flopping at the boundary.

`OBJECT ENCODING` shows which one a key uses. Live, with the real 8 KB limit: a 4-item `tasks` list → `listpack`, and 1,500 items → `quicklist`.

### Plumbing changes

- **`RedisObject` can now hold a list.** Its value is a `String` or a `RedisList`. `TYPE_LIST = 1 << 4` sits in the same packed type byte as Lesson 13. For lists, the encoding is read live from the `RedisList`, because it changes as the list grows.
- **`WRONGTYPE` both ways:** `GET` / `INCR` on a list, and list commands on a string.
- **`EXPIRE` keeps the list:** it now copies the object with a new deadline (`withExpiry`), instead of rebuilding it as a string.
- **AOF:** a list is rewritten as one `RPUSH key v1 … vn`, plus `PEXPIREAT key <ms>` if it has a TTL. `PEXPIREAT` was added for that, as a real Redis command with an absolute deadline in milliseconds.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Real byte-level listpack, not an `ArrayDeque` | See the memory ideas in action; byte-exact tests | Same format |
| Size limit in bytes (8 KB), not entry count | Matches Redis's default `-2` | `list-max-listpack-size` supports both |
| Shrink back to listpack below half the limit | Stops flip-flopping at the boundary | Same rule |
| Each insert copies the byte array | Simple, and shows why big listpacks are split | `realloc` + `memmove` |
| `LRANGE` walks the list from the start | Fine for now | Same idea; it can start from the tail for negative ranges |

## Lesson 19: BGREWRITEAOF in the background

The **B** in `BGREWRITEAOF` stands for *background*, but until now ours ran on the event loop: build every command, write the file, `fsync`, rename. While the disk worked, **every client froze**. This is the last step of DiceDB's original series (`cc5fd95`).

### How Redis does it: `fork()`

Redis calls `fork()`. The OS clones the process, and the child gets its **own copy of memory at that instant**: a perfect point-in-time snapshot. The child writes the file while the parent keeps serving clients.

The copy is nearly free thanks to **copy-on-write**: parent and child share the same physical memory pages, and a page is only duplicated when one of them writes to it. A 10 GB Redis can fork in milliseconds.

DiceDB's commit calls `fork` straight from Go. It's a direct imitation of Redis, but risky: Go's runtime is multi-threaded, and `fork` only clones the calling thread.

### Why we can't, and what we do instead

The JVM can't `fork()` itself (it's multi-threaded, and Java has no API for it). So we split the job in two:

```
event loop thread                          aof-rewriter thread
─────────────────                          ───────────────────
BGREWRITEAOF
  snapshot = commands for every live key
  hand snapshot to the writer   ────────▶  encode RESP
  reply "+Background … started"            write temp file, fsync
keep serving clients ⟲                     atomic rename → done
```

1. **The snapshot is taken on the event loop**, so it's consistent: no command can run halfway through it. Strings are immutable in Java, so the snapshot just keeps references. Lists are copied out into a fresh `List<String>`.
2. **The slow part runs on a background thread**: encoding, writing megabytes, and waiting for `fsync`. It only ever touches the snapshot, never the live store, so there are still no locks.

It's the same idea as `fork`, done by hand: freeze a consistent view cheaply, then do the expensive I/O elsewhere.

### Measured

A 2,000,000-item list (36.9 MB of AOF):

```
BGREWRITEAOF reply in 25 ms        ← snapshot on the event loop
worst PING while rewriting: 2.0 ms ← clients keep being served
Background AOF rewrite finished (1 commands)
```

### The rules that keep it safe

- **One rewrite at a time.** A second `BGREWRITEAOF` gets `-ERR Background append only file rewriting already in progress`, Redis's own reply.
- **Shutdown waits for it.** Shutdown saves synchronously. If a slow background rewrite finished *after* that save, it would rename an **older** snapshot over the newer file and lose data. So `saveAof()` first waits for any running rewrite, then saves. There's a test that recreates the race with a writer that sleeps 300 ms.
- **The writer is injectable.** Tests pass `Runnable::run` (write immediately) or a list that collects the task (write later, when the test says), so "replies before writing" and "the snapshot is point-in-time" are tested without timing guesses.

### Still missing vs Redis

Redis also logs **every write command** to the AOF as it happens (`appendonly yes` with `appendfsync everysec`), so even `kill -9` loses at most a second. We only save on rewrite and on shutdown. Real incremental AOF is a good future lesson.

### Decisions

| Decision | Why | Redis / DiceDB does |
| --- | --- | --- |
| Snapshot on the loop, write on a thread | The JVM can't fork; the snapshot stays consistent with no locks | Redis: `fork()` + copy-on-write. DiceDB: raw `fork` syscall from Go |
| One rewrite at a time | Two writers would race on the same file | Same as Redis |
| Shutdown awaits the background rewrite | An older snapshot must never overwrite a newer one | Redis: kills the child, then saves |
| Reply `+Background append only file rewriting started` | Same text as Redis | DiceDB: `+OK` |

**Q: Have we implemented geospatial queries?**
Not at the time (built in Lesson 22). Redis has no separate geo type: `GEOADD` stores each place in a **sorted set**, using a 52-bit **geohash** of its latitude and longitude as the score. Nearby places get nearby scores, so `GEOSEARCH` is a few range scans on the sorted set plus a distance check. So geo comes right after sorted sets.

## Lesson 20: Sets, intset, listpack and hashtable

DiceDB never built sets, but Arpit's course talks about **intset** as Redis's trick for small sets of numbers. We build sets the way Redis 7.2 does: three encodings, chosen by what the set holds.

Commands: `SADD` / `SREM key m [m …]` (reply: how many were really added or removed), `SISMEMBER`, `SMEMBERS`, `SCARD`, `SINTER`, `SUNION`, `SDIFF`. The key disappears when its last member is removed.

### The three encodings

```
SADD ids 30 10 20        → intset     (all integers, ≤ 512 of them)
SADD ids bob             → listpack   (has a string, ≤ 128 members, each ≤ 64 bytes)
SADD big 1 … 600         → hashtable  (over a limit; it never goes back)
```

| Encoding | When | Lookup | Memory |
| --- | --- | --- | --- |
| **intset** | Every member is a canonical integer, ≤ 512 | Binary search, O(log n) | 2, 4 or 8 bytes per member |
| **listpack** | Small, with strings | Linear scan, O(n), but n ≤ 128 | About 1 + length + 1 bytes per member |
| **hashtable** | Anything bigger | O(1) | Dozens of bytes per member |

The same idea as lists: for small sizes, a packed array scanned linearly beats a hash table, because it fits in a few cache lines and has no pointers.

### The intset layout

```
[ width : 4 ][ count : 4 ][ v0 ][ v1 ] … sorted ascending, every value the same width
```

Our test pins `SADD s 5 -1 300`:

```
02 00 00 00  03 00 00 00   FF FF   05 00   2C 01
width = 2    count = 3     -1      5       300
```

- **Sorted**, so `SISMEMBER` is a binary search and `SMEMBERS` comes back in numeric order.
- **One width for all**, so element `i` sits at `8 + i × width`. No per-entry header like a listpack has, which makes random access possible.

### The upgrade trick

Add `100000` to a 2-byte intset: it doesn't fit in 16 bits, so **every** value is rewritten at 4 bytes. Two details make it cheap:

1. A value that forced an upgrade is bigger than everything (if positive) or smaller than everything (if negative), so it goes **at the very end or the very start**. No search needed.
2. Values are copied **from the back**, so the widened array can be filled in place without overwriting entries not yet moved. Ours uses a fresh array, but the order is the same.

There's no downgrade: removing the big value leaves the set at the wider width.

### Conversions

- **intset → listpack:** a non-integer arrives, and the set is still small enough for a listpack. (`"007"` counts as a string: the same `isCanonicalLong` rule as lists and the `int` string encoding.)
- **intset → hashtable:** more than 512 integers, or a string that's too long.
- **listpack → hashtable:** more than 128 members, or a member over 64 bytes.
- Never back down, the same as Redis. Shrinking a hashtable back would cost more than it saves.

### Set algebra

- **`SINTER`** walks the **smallest** set and checks each member against the others. A missing key is an empty set, so the result is empty.
- **`SUNION`** collects everything, and missing keys are skipped.
- **`SDIFF`** keeps the members of the first set found in none of the others.

### Plumbing

- `RedisObject` gets `TYPE_SET = 2 << 4` and the encodings `ENCODING_HT = 2` and `ENCODING_INTSET = 6`, the same numbers as Redis's `OBJ_ENCODING_*`.
- `GET` now checks "is it a string" instead of "is it a list", so it covers every future type.
- `Listpack` gained `removeFirst(value)` for `SREM`.
- **AOF:** a set is rewritten as one `SADD key m1 … mn`, plus `PEXPIREAT` if it has a TTL. Replaying it picks the same encoding again.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Byte-level intset with width upgrade | The core idea, tested byte for byte | Same format |
| Limits 512 / 128 / 64 | Redis 7.2 defaults | `set-max-intset-entries`, `set-max-listpack-entries`, `set-max-listpack-value` |
| `HashSet<String>` for the hashtable | Java's own hash table; our own comes with hashes | `dict` with incremental rehashing |
| `SINTER` starts from the smallest set | Fewest lookups | Same, it sorts the sets by size |

## Lesson 21: Sorted sets, listpack and skiplist

A sorted set maps each **member** to a **score**, and keeps the members ordered by score (ties are broken by member name). It's what powers leaderboards, priority queues, rate limiters, and, next lesson, geo search.

Commands: `ZADD key [NX|XX] [CH] score member [score member …]`, `ZINCRBY`, `ZREM`, `ZSCORE`, `ZCARD`, `ZRANK` (0-based), `ZRANGE key start stop [WITHSCORES]`, `ZRANGEBYSCORE key min max [WITHSCORES]`. Scores accept `-inf` / `+inf`, and a `(` prefix in a range means "exclusive".

```
ZADD board 50 ann 80 bob 65 cat
          ┌──────────────────────────────┐
 by score │ ann(50) → cat(65) → bob(80)  │   ZRANGE board 0 -1   → ann cat bob
          └──────────────────────────────┘   ZRANK board cat      → 1
                                             ZSCORE board bob     → 80
                                             ZRANGEBYSCORE 60 90  → cat bob
```

### Small: one listpack, member and score side by side

```
[ header ][ ann ][ 50 ][ cat ][ 65 ][ bob ][ 80 ][ FF ]
            └─ pair ─┘   └─ pair ─┘   └─ pair ─┘
            always kept sorted by score
```

Used while there are **≤ 128 members, each ≤ 64 bytes** (`zset-max-listpack-entries`, `zset-max-listpack-value`). Integer scores are stored as listpack integers, so `50` takes 1 byte.

### Big: a skiplist **and** a hash map

```
   hash map (member → score)                     skiplist (ordered by score)
  ┌──────────────┐
  │ ann  →  50   │       L3  HEAD ─────────────────────────────▶ bob ─▶ nil
  │ bob  →  80   │       L2  HEAD ──────────────▶ cat ─────────▶ bob ─▶ nil
  │ cat  →  65   │       L1  HEAD ─▶ ann ───────▶ cat ─────────▶ bob ─▶ nil
  └──────────────┘                    50           65             80
  ZSCORE: O(1)                ZRANK / ZRANGE / ZADD / ZREM: O(log n)
```

Why two structures? Each answers a different question fast. "What's bob's score?" is a hash lookup. "Who is 3rd?" or "who scores 60 to 90?" needs order, and that's the skiplist. Real Redis shares the member strings between them, so the cost is mostly pointers.

### How a skiplist works

A skiplist is a sorted linked list with **express lanes**. Level 1 links every node. Each higher level links roughly a quarter as many, skipping ahead.

```
search for 65:
L3  HEAD ───────────────────────────────▶ bob(80)    80 > 65 → don't move, drop down ↓
L2  HEAD ──────────────────▶ cat(65)                 65 found ✓
L1  HEAD ─▶ ann(50) ─▶ cat(65) ─▶ bob(80)
```

**Insert:** search for the spot, remembering the last node visited on each level (the `update[]` array). Then pick a **random height**: start at 1, and add a level with probability ¼, up to 32. Splice the node into each level it reaches.

```
P(height ≥ 2) = 1/4    P(height ≥ 3) = 1/16    P(height ≥ 4) = 1/64 …
→ expected levels ≈ log₄(n): 1,000,000 members ≈ 10 levels
```

No rotations or rebalancing like a red-black tree: the coin flips keep it balanced *on average*. Our test inserts 100,000 members and checks the height stays ≤ 14.

### Rank for free: spans

Every link also stores its **span**: how many level-1 nodes it jumps over. Add the spans along the search path and you have the rank, without counting node by node.

```
                span=3
L2  HEAD ─────────────────────▶ cat
L1  HEAD ─▶ abe ─▶ ann ─▶ cat
    span:  1      1      1

ZRANK cat = (sum of spans on the path) − 1 = 3 − 1 = 2
```

`ZRANGE 500000 500010` works the same way in reverse: walk down using spans to land on rank 500,000 in O(log n), then follow level 1 for 11 nodes.

### Why a skiplist and not a balanced tree?

Antirez's own reasons:

1. **Simpler:** about 200 lines, no rotations, easy to debug.
2. **Range-friendly:** find the start, then just walk level 1 forward. `backward` pointers make reverse ranges just as easy.
3. **Rank is cheap:** spans give O(log n) `ZRANK`. In a tree you'd need subtree sizes kept updated through every rotation.
4. **Tunable:** p = ¼ gives about 1.33 pointers per node on average, fewer than a tree's 2.

### Measured

```
ZADD 1,000,000 members (redis-cli --pipe) → encoding: skiplist
ZRANK big player-777777                    → 777777
10,000 ZRANK calls over the network        → 33 µs each, round trip included
```

### Gotchas

- **Ties:** equal scores are ordered by member name (byte compare), so `ZRANGE` is always deterministic.
- **Score format:** `50` prints as `50`, not `50.0`, and infinities print as `inf` / `-inf`, like Redis. `nan` is rejected.
- **`ZADD` replies** with how many were *added*. With `CH`, it counts changed scores too.
- **AOF:** rewritten as one `ZADD key s1 m1 s2 m2 …`.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Listpack while ≤ 128 members, each ≤ 64 bytes | Packed and cache-friendly while small | Same defaults |
| Skiplist + hash map when big | O(log n) order queries and O(1) score lookups | Same (`zskiplist` + `dict`) |
| p = ¼, max level 32, spans on every link | Exactly Redis's skiplist | Same |
| Listpack changes rebuild the array | Simple; n ≤ 128 so it's cheap | Inserts in place with `memmove` |
| Injectable `Random` for levels | Deterministic tests | Uses `random()` |

## Lesson 22: Geospatial, a geohash in a sorted set

Redis has **no geo type**. `GEOADD` turns a longitude and latitude into one 52-bit number, the **geohash**, and stores it as the member's score in an ordinary **sorted set**. Everything else is sorted-set range queries plus a little math.

Commands: `GEOADD key [NX|XX] [CH] lon lat member …`, `GEOPOS`, `GEODIST key a b [m|km|ft|mi]`, `GEOHASH`, `GEOSEARCH key FROMMEMBER m | FROMLONLAT lon lat  BYRADIUS r unit | BYBOX w h unit  [ASC|DESC] [COUNT n [ANY]] [WITHDIST] [WITHHASH] [WITHCOORD]`.

```
GEOADD Sicily 13.361389 38.115556 Palermo
                 │          │
                 └── 52-bit geohash ──▶ ZADD Sicily 3479099956230698 Palermo
                                        (it's just a sorted set: ZRANGE, ZREM, ZCARD all work)
```

### Step 1: turn each coordinate into 26 bits by halving

Each bit answers "is it in the left half or the right half?" of the range that's left.

```
longitude 13.36, range [-180, 180]
  [-180 ────────── 0 ────────── 180]   13.36 ≥ 0      → 1   new range [0, 180]
             [0 ──── 90 ──── 180]      13.36 < 90     → 0   new range [0, 90]
              [0 ── 45 ── 90]          13.36 < 45     → 0   new range [0, 45]
               [0 22.5 45]             13.36 < 22.5   → 0   …
   … 26 times → 26 bits, each halving the range
```

Latitude works the same way over **[-85.05112878, 85.05112878]**: the Web-Mercator limit, the same as map tiles, which is why `GEOADD … 10 86` is rejected.

### Step 2: interleave the bits

```
Palermo   lon 13.36 bits:  1   0   0   0   1 …
          lat 38.12 bits:    1   0   1   1   1 …
                            ↓↓  ↓↓  ↓↓  ↓↓  ↓↓
geohash:                   1 1 0 0 0 1 0 1 1 1 …   lon, lat, lon, lat … = 52 bits
                           = 3479099956230698 in decimal (check: its top 10 bits are exactly these)
```

Why interleave? Every **pair** of bits splits the current box into 4 quadrants, so a hash's **prefix** names a box, and longer prefixes name smaller boxes inside it:

```
step 1 (2 bits)         step 2 (4 bits)
┌─────┬─────┐           ┌──┬──┬──┬──┐
│ 01  │ 11  │           │  │  │  │  │
├─────┼─────┤    →      ├──┼──┼──┼──┤      the curve visits cells in a Z pattern,
│ 00  │ 10  │           │  │  │ ◀── 1101 lives inside box 11
└─────┴─────┘           └──┴──┴──┴──┘      so nearby places ≈ nearby numbers
```

**Nearby on the map ⇒ nearby scores ⇒ one `ZRANGEBYSCORE` finds a whole box.** That's the trick that turns a 2-D search into 1-D range scans.

### How precise is 52 bits?

```
step 26 cell ≈ 0.6 m wide × 0.3 m tall at the equator
GEOADD 13.361389 38.115556 → GEOPOS 13.361389338970184 38.115556395496299
                                         ▲ the centre of the tiny cell, not your exact input
```

That's why `GEOPOS` doesn't echo your input exactly. Redis has the same "error", and ours matches it to 17 digits.

### Step 3: search = 9 boxes, then a distance check

A circle near a cell's edge spills into its neighbours, so one box isn't enough:

```
GEOSEARCH … FROMLONLAT 15 37 BYRADIUS 200 km

  ┌────────┬────────┬────────┐
  │  NW    │   N    │  NE    │   1. pick a step so one cell ≥ the radius
  ├────────┼────────┼────────┤      (bigger radius → fewer bits → bigger cells)
  │   W    │  ⊙──── │───E    │   2. take the centre cell + its 8 neighbours
  │        │ centre │        │   3. each cell = one score range
  ├────────┼────────┼────────┤      [hash << (52−2·step), (hash+1) << (52−2·step))
  │  SW    │   S    │  SE    │   4. ZRANGEBYSCORE each range
  └────────┴────────┴────────┘   5. keep only points whose real distance ≤ radius
```

Step 5 matters: the 9 squares cover the circle *and* its corners, so candidates are filtered by **haversine distance**. If the 3 × 3 block still doesn't cover the circle's bounding box (it happens near cell edges and high latitudes), the step drops by one, making the cells 2× bigger.

**Haversine:** the great-circle distance on a sphere, with Earth's radius taken as 6,372,797.560856 m (the same constant Redis uses, so `GEODIST` matches it to the last printed digit).

### Verified against Redis's own documentation

```
ZSCORE  Sicily Palermo                         → 3479099956230698   ✓ same as Redis docs
GEODIST Sicily Palermo Catania                 → 166274.1516        ✓
GEOHASH Sicily Palermo Catania                 → sqc8b49rny0 sqdtr74hyu0 ✓
GEOSEARCH Sicily FROMLONLAT 15 37 BYRADIUS 200 km ASC WITHDIST
                                               → Catania 56.4413, Palermo 190.4424 ✓
```

Plus a test that drops 2,000 random points around Dubai and checks `GEOSEARCH` finds **exactly** the ones a brute-force distance check finds, with nothing missed at cell edges.

### `GEOHASH` vs the score

`GEOHASH` returns the 11-character string used by geohash.org (base32, 5 bits per character). It re-encodes with latitude over **[-90, 90]**, the standard geohash range, instead of the Mercator range, so the string works in other tools. The 11th character is always `0` because 52 bits fill only 10.4 characters.

### Gotchas

- **Order is longitude, latitude**, not lat/lon. That's the classic bug.
- Without `ASC` / `DESC`, results come in "found" order. `COUNT` without `ANY` sorts ascending first, then cuts.
- `GEOPOS` prints 17 significant digits. Redis uses C's `long double` and prints more (`13.36138933897018433`), and the first 17 match.
- No `TYPE` command yet, but `OBJECT ENCODING` shows `listpack` / `skiplist`, because it really is a sorted set.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Store the geohash as the sorted set score | Reuses everything from Lesson 21; ranges become box queries | Same |
| 26 bits per axis, Mercator latitude limits | Fits exactly in a double's 53-bit mantissa, so the score is exact | Same |
| 9 cells + haversine filter, step from radius | Covers edge cases with only 9 range scans | Same algorithm (`geohashGetAreasByRadius`) |
| Neighbours found by stepping one cell width | Easier to follow than Redis's bit-twiddling `move_x` / `move_y` | Bit operations on the hash |
| Cell centre computed as (min + max) / 2 | Matches Redis's floating-point rounding digit for digit | Same formula |

## Lesson 23: Hashes, and our own dict with incremental rehashing

A hash is a small map stored under one key: `user:1 → {name: ann, age: 30}`.

Commands: `HSET key f v [f v …]` (reply: new fields), `HGET`, `HDEL`, `HEXISTS`, `HLEN`, `HGETALL`, `HKEYS`, `HVALS`, `HINCRBY`.

### Small: listpack, field and value side by side

```
HSET user:1 name ann age 30
[hdr][ name ][ ann ][ age ][ 30 ][FF]
      └── pair ───┘ └─ pair ──┘      insertion order kept; HGET scans the pairs
```

Used while there are **≤ 512 fields** (128 before Redis 8; the fuzzer in Lesson 33 caught this) **and every field and value ≤ 64 bytes** (`hash-max-listpack-entries`, `hash-max-listpack-value`). Past either limit it becomes a hashtable, and it never converts back.

### Big: a hash table, and why we wrote our own

Java's `HashMap` resizes **all at once**: one `put` can copy millions of entries while every client waits. Redis's `dict` never does that. So we built `Dict<K, V>` the Redis way.

```
index = mix(hash(field)) & (size − 1)        size is a power of 2, so & replaces %

table (size 8)
 0 │ ─
 1 │ ─▶ [age → 30]
 2 │ ─
 3 │ ─▶ [name → ann] ─▶ [city → dxb]       collision → chain in the same bucket
 …
```

### Incremental rehashing, step by step

When the table is full (entries ≥ buckets, load factor 1), Redis doesn't copy. It opens a **second table** twice the size and moves **one bucket per operation**:

```
① full: 4 entries in 4 buckets           ② next insert starts a rehash

ht[0] (4)        ht[1] —                  ht[0] (4)        ht[1] (8)
 0 │ a            (none)                   0 │ a  ◀ rehashidx = 0
 1 │ b                                     1 │ b
 2 │ c                                     2 │ c
 3 │ d                                     3 │ d             4 │ e  ◀ new keys go to ht[1]

③ every get / put / remove moves one bucket   ④ ht[0] empty → swap

ht[0] (4)        ht[1] (8)                ht[0] (8)        ht[1] —
 0 │ (moved)      0 │ a                    0 │ a            rehashidx = −1
 1 │ (moved)      4 │ e                    4 │ e            (not rehashing)
 2 │ c ◀ rehashidx = 2                     5 │ b
 3 │ d            5 │ b                    …
```

While rehashing:

| Operation | Where it looks |
| --- | --- |
| `get` / `remove` | `ht[0]` first, then `ht[1]` |
| `put` (new key) | always `ht[1]`, so `ht[0]` only shrinks |
| every operation | also calls `rehashStep()`: move one bucket (skipping at most 10 empty ones) |

So a resize of 10 million entries is paid in tiny pieces across 10 million commands, never as one pause. It's the same rule as the background AOF rewrite: **nothing slow on the loop**.

**Shrinking:** when fewer than 10% of buckets are used, the table rehashes down the same way. It shrinks in stages (1024 → 128 → …), because a shrink can't start while another rehash is running. Real Redis also rehashes for 1 ms at a time from its background cron. We only step on operations.

### Why mix the hash?

`index = hash & (size − 1)` uses only the **low bits** of the hash. Java's `String.hashCode()` has weak low bits for similar keys (`f1`, `f2`, `f3` …), so we stir it with a MurmurHash-style finalizer first. Redis uses SipHash, which also protects against attackers crafting colliding keys.

### Measured

```
HSET user:1 name ann age 30            → listpack
500,000 fields via redis-cli --pipe    → hashtable, HGET big f424242 → v424242
DictTest: 50,000 random put/get/remove ops match java.util.HashMap exactly,
          including in the middle of rehashes
```

### The bug the tests caught

The first version of `convertToDict()` set `dict = new Dict<>()` and *then* read the old entries via `entries()`. But `entries()` checks `dict != null` first, so it read the new, empty dict, and every field from the listpack was silently lost on conversion. The 129-field test caught it (`HLEN` returned 1). The fix: read the entries before switching. Sets and sorted sets were checked for the same mistake, and both were fine.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Listpack while ≤ 512 fields, values ≤ 64 bytes | Packed and cache-friendly while small | Same defaults as Redis 8 (Redis 7: 128) |
| Our own `Dict` with two tables + `rehashidx` | `HashMap` resizes all at once; we must never block the loop | Same design (`dict.c`) |
| Grow at load factor 1, shrink below 10% | Redis 7 thresholds | Same, plus a forced grow at load factor 5 if a fork is running |
| One bucket per operation, up to 10 empty skips | Bounded work per command | Same, plus 1 ms rehash slices in `serverCron` |
| Murmur finalizer on `hashCode()` | Spreads the low bits | SipHash-1-2 with a random seed |

## Lesson 24: How strings grow (SDS)

Lesson 13 covered **which** encoding a string gets (`int`, `embstr` ≤ 44 bytes, `raw`). This lesson covers how a `raw` string **grows**, through `APPEND`.

Commands: `APPEND key value` (reply: new length), `STRLEN`, `GETRANGE key start end`, and `DEBUG SDSLEN key` to look inside.

### SDS: Simple Dynamic String

C strings don't know their own length (`strlen` walks to the `\0`), and they can't grow without a copy. Redis wraps every string in an **SDS**: a small header in front of the bytes.

```
          header (sdshdr8, 3 bytes)
        ┌─────┬───────┬───────┐
        │ len │ alloc │ flags │ h e l l o   w o r l d \0 · · · · · · · · · · ·
        └─────┴───────┴───────┘ └──────── len = 11 ────────┘└──── spare: 11 ────┘
                                 └────────────── alloc = 22 ──────────────────┘
```

- `len` makes length checks O(1), and makes strings **binary safe**: a `\0` inside is fine.
- `alloc − len` is **spare room**. An append that fits costs no copy.
- The header itself grows with the string: `sdshdr8` (3 bytes) while alloc < 256, `sdshdr16` (5) under 64 KB, then `sdshdr32` (9). Small strings don't pay for big headers.

### The growth rule (greedy preallocation)

When an append doesn't fit, Redis allocates **more than it needs**:

```
needed = len + added
if needed < 1 MB:  alloc = needed × 2          (double)
else:              alloc = needed + 1 MB       (step by 1 MB)
```

Watch it live (`SET log start`, then append 8 bytes three times):

```
APPEND #1  len 13  avail 13   ← grew: needed 13 → alloc 26
APPEND #2  len 21  avail  5   ← fit in the spare room, no copy
APPEND #3  len 29  avail 29   ← grew again: needed 29 → alloc 58
```

Why double? 100,000 one-byte appends cause only **16** copies (2, 6, 14, 30 … 131,070 bytes) instead of 100,000. That's amortised O(1) per append, the same trick as Java's `ArrayList` and Go's slices. Past 1 MB, doubling would waste too much, so it steps by 1 MB instead.

### embstr → raw on the first append

```
SET greeting hello          → embstr   (object header + SDS in one allocation, exact size)
APPEND greeting " world"    → raw      (a separate SDS that can grow: len 11, avail 11)
```

An `embstr` lives in the same memory block as its object header, so it can't grow in place. Redis treats embstr as **read-only**: any modification first copies it to a `raw` SDS, and then the growth rule applies.

### How we built it

`Sds` is a `byte[] buffer` plus an `int length`: `buffer.length` is `alloc`, and the difference is the spare room. `RedisObject` can now hold an `Sds` as a string value (encoding `raw`), and `APPEND` mutates it **in place**, just like Redis. `GET` reads it back as a `String`.

Also fixed along the way: `INCR` used to require the `int` encoding, so `SET n 1; APPEND n 2; INCR n` failed. Redis parses the text instead, so `INCR` now does too, and gives `13`.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Double below 1 MB, +1 MB above | Amortised O(1) appends, bounded waste | Same (`SDS_MAX_PREALLOC`) |
| First `APPEND` copies embstr → raw | embstr can't grow in place | Same |
| Header type from alloc size | Shows the 3 / 5 / 9-byte headers | Same idea; jemalloc may round alloc up further |
| `DEBUG SDSLEN` shows len, avail and header | Lets you watch growth live | Same command, more fields |
| 512 MB limit on `APPEND` | Redis's `proto-max-bulk-len` default | Same error text |

## Lesson 25: HyperLogLog, counting millions of uniques in 12 KB

**Cardinality** means "how many *distinct* things?": unique visitors, unique search terms, unique IPs. A set gives the exact answer, but a set of 10 million user IDs costs hundreds of MB. A **HyperLogLog** answers within **~0.81%** using at most **12 KB**, whether you add a thousand items or a billion.

Commands: `PFADD key elem …` (1 if the estimate may have changed), `PFCOUNT key [key …]` (several keys = the size of their union), `PFMERGE dest src …`, and `PFDEBUG ENCODING key`. (PF is for Philippe Flajolet, who invented it.)

### The intuition: coin flips

```
Someone says "my longest run of heads in a row was 10."
How many times did they flip?  Probably around 2¹⁰ ≈ 1,000.

Hash each element to random-looking bits. Count the zeros before the first 1:
  …1000   → 3 zeros, the first 1 at position 4   (happens 1 time in 16)
  …0001   → 0 zeros, the first 1 at position 1   (happens 1 time in 2)
The longest run seen across all elements ≈ log₂(number of distinct elements).
The same element always hashes the same, so duplicates never change anything.
```

One run-length is a noisy guess, so HLL keeps **16,384 separate guesses** (registers) and averages them.

### Where each element goes

```
MurmurHash64A(element) → 64 bits
┌──────────────── 50 bits ────────────────┬──── 14 bits ────┐
│  count trailing zeros here, + 1          │ register index  │
└──────────────────────────────────────────┴─────────────────┘
                     │                              │
                     ▼                              ▼
          run = 1 … 51                   which of 16,384 registers
          registers[index] = max(registers[index], run)

real examples (computed with our MurmurHash64A, the same as Redis):
  "a"   → register 12711, run 2
  "ann" → register 10757, run 1
  "bob" → register 11962, run 4
```

Each register only remembers the **longest run it has seen**, which fits in **6 bits** (0 to 63, max 51). 16,384 × 6 bits = 98,304 bits = **12,288 bytes**.

### Turning registers into a count

Redis 5+ uses **Otmar Ertl's improved estimator**: build a histogram of register values, then combine it with two correction series (`σ` for empty registers, `τ` for saturated ones) and the constant `α∞ = 0.7213`:

```
histogram:  value 0 ████████████████  (registers never hit)
            value 1 ████████
            value 2 ████
            value 3 ██
            …
estimate ≈ α∞ · m² / (m·τ(…) + Σ histogram[j] / 2ʲ + m·σ(histogram[0]/m))
```

It's accurate across the whole range, from 1 to billions, without the old "small range correction" switch. Standard error: 1.04 / √16384 ≈ **0.81%**.

### Two encodings: sparse first, dense later

A new HLL has 16,384 zero registers, and storing 12 KB of zeros would be silly. So it starts **sparse**: run-length encoded with three opcodes.

```
ZERO   00xxxxxx            1 byte   "1–64 zero registers"
XZERO  01xxxxxx yyyyyyyy   2 bytes  "1–16,384 zero registers"
VAL    1vvvvvxx            1 byte   "1–4 registers, each = value 1–32"

empty HLL:   XZERO(16384)                                   = 2 bytes
after "a":   71 A6 │ 84 │ 4E 57                              = 5 bytes (real Redis 8.6 bytes)
             XZERO(12711) VAL(2, ×1) XZERO(3672)            12711 + 1 + 3672 = 16384 ✓
```

It turns **dense** (the flat 6-bit array) when the sparse form passes **3,000 bytes**, or when a register needs a value above 32 (VAL can't hold it). It never goes back.

```
dense: 6-bit registers packed across byte boundaries
byte:     [ 0 ][ 1 ][ 2 ] …
bits:     r0:6 r1:2|r1:4 r2:4|r2:2 r3:6 …   register i lives at bit i × 6
```

### It's just a string

Like Redis, an HLL is stored as an ordinary **string value** with a 16-byte header:

```
┌ "HYLL" ┬ enc ┬ 3 unused ┬── cached count (8 bytes, LE) ──┐┌─ registers (sparse ops or 12,288 dense bytes) ─┐
   4 B     1 B     3 B       top bit set = "cache invalid"
```

So `GET`, `STRLEN` and the AOF all just work, and `OBJECT ENCODING` says `raw`. `PFCOUNT` stores its answer in the header, so asking twice is free until the next `PFADD` changes a register. A plain string that isn't a valid HLL gets `WRONGTYPE Key is not a valid HyperLogLog string value.`

### Verified byte for byte against real Redis 8.6

The same elements went into `redis-server` and myredis side by side:

| Elements added | Real Redis PFCOUNT | Ours | Encoding | Raw bytes identical? |
| --- | --- | --- | --- | --- |
| 1 | 1 | 1 | sparse, 21 B | ✅ |
| 100 | 99 | 99 | sparse, 287 B | ✅ |
| 1,000 | 1,003 | 1,003 | sparse, 1,900 B | ✅ |
| 5,000 | 4,970 | 4,970 | dense, 12,304 B | ✅ |
| 100,000 | 100,165 | 100,165 | dense | ✅ |
| 1,000,000 | 1,003,993 | 1,003,993 | dense | ✅ |

`PFMERGE` and multi-key `PFCOUNT` matched too. Identical bytes mean the same hash function (MurmurHash64A, seed `0xadc83b19`), the same register layout, the same sparse opcodes, the same promotion point and the same estimator.

### How we built it

- `HyperLogLog` works on `byte[]`. `add` decodes to a 16,384-entry register array, updates it, then **re-encodes** (sparse or dense).
- Redis's `hllSparseSet` edits the sparse bytes in place, splitting and merging opcodes. Re-encoding from scratch is simpler to read and produces identical bytes, as the comparison shows.
- The value is stored as an `Sds` (Lesson 24), the raw string type.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| p = 14 (16,384 registers × 6 bits) | 12 KB, 0.81% error | Same |
| MurmurHash64A, seed `0xadc83b19` | Needed for byte-identical HLLs | Same |
| Ertl estimator | Accurate from 1 to billions with one formula | Same (since Redis 5) |
| Sparse until 3,000 bytes or a value > 32 | Small HLLs stay tiny | Same (`hll-sparse-max-bytes`) |
| Decode → update → re-encode | Easy to follow, same bytes | Edits sparse opcodes in place |
| Stored as a raw string with the `HYLL` header | `GET` / AOF work unchanged | Same |

**Q: What is the roadmap, and where does WATCH come in?**
The roadmap is just our own to-do list once DiceDB's series ran out: Redis features worth building, in a sensible order. `WATCH` belongs to transactions (Lesson 17). `MULTI`/`EXEC` run commands back to back, but they can't say "only run this if nobody changed my key since I read it". `WATCH key` adds that: if a watched key changes before `EXEC`, the whole transaction is cancelled and `EXEC` returns nil. That's **optimistic locking**: no lock is taken, you just retry if you lost the race.

```
client A: WATCH balance → GET balance (100) → MULTI → SET balance 90 → EXEC
client B:                         SET balance 50  ↑ (sneaks in here)
                                                   └─ A's EXEC returns nil: retry
```

**Q: Does Redis support LFU too?**
Yes, since Redis 4.0: `allkeys-lfu` and `volatile-lfu` evict the **least frequently** used keys instead of the least recently used ones. It reuses the same 24-bit field as LRU, split in two:

```
24-bit lru field
┌────────── 16 bits ──────────┬──── 8 bits ────┐
│ last decrement time (minutes)│ log counter    │
└──────────────────────────────┴────────────────┘
```

The 8-bit counter is **logarithmic** (a Morris counter): each access bumps it only with probability `1 / ((counter − 5) × lfu-log-factor + 1)`, so 255 means roughly a million hits. New keys start at 5, so they aren't evicted instantly, and the counter **decays** by 1 per idle minute (`lfu-decay-time`) so yesterday's hot key can cool down. `OBJECT FREQ key` shows it. Not built in myredis yet.

## Lesson 26: LFU, evicting the least *frequently* used

LRU has one blind spot: a key read once, just now, looks hotter than a key read 10,000 times five minutes ago. A single scan over old data can flush the real hot keys. **LFU** (Redis 4.0+, `allkeys-lfu`) ranks keys by **how often** they're used instead.

```
LRU asks: "when was it last used?"   scan touches cold key → cold key looks hot  ✗
LFU asks: "how often is it used?"    scan touches cold key → counter 5 → 6       ✓
```

### No extra memory: the same 24 bits, split in two

```
LRU:  ┌──────────── 24-bit clock (seconds) ─────────────┐
LFU:  ┌──── 16 bits: last decay time (minutes) ────┬── 8 bits: counter ──┐
```

Our `RedisObject.lastAccessedStamp` already holds 24 bits, so LFU just reads it differently. That's why switching policy at runtime takes a while to settle: old LRU stamps get read as LFU counters (Redis warns about this in its `OBJECT FREQ` error).

### An 8-bit counter that counts to a million (Morris counter)

A plain 8-bit counter would max out at 255 hits. Redis makes each step up **harder than the last**:

```
on every access:
  p = 1 / ((counter − 5) × lfu-log-factor + 1)       lfu-log-factor = 10
  with probability p: counter++

counter:   5 ─► 6 ─► … ─► 10 ─────► 18 ─────────► 142 ──────────► 255
hits:      0          ~100     ~1,000       ~100,000         ~1,000,000
```

It stores roughly log(hits), which is all eviction needs: "hot", "warm" or "cold".

### Two more rules

- **New keys start at 5**, not 0. Otherwise every brand-new key would be the first evicted, before it had a chance to be read.
- **Decay:** on each access (and when sampling for eviction), the counter drops by 1 for every idle minute since the stored time (`lfu-decay-time = 1`). Yesterday's hot key cools down to 0.

```
counter 20, untouched for 3 minutes → read as 17
counter 20, untouched for 1 hour    → read as 0
```

### Eviction reuses the LRU pool

The sampling and the 16-slot pool from Lesson 15 stay the same. Only the score changes. Redis turns the counter into an "idle-like" number so the pool's "evict the biggest" logic still works:

```
LRU score = idle seconds          (bigger = evict first)
LFU score = 255 − counter         (bigger = evict first)
```

We split `EvictionPool.offer` into `offerScore(key, score)` so both policies share one pool.

### Commands

- `CONFIG SET maxmemory-policy allkeys-lfu` (also `allkeys-lru`, `allkeys-random`) and `CONFIG GET maxmemory-policy`.
- `OBJECT FREQ key` shows the counter. It errors unless an LFU policy is on, and `OBJECT IDLETIME` errors the other way round, with Redis's exact messages.

### Side by side with real Redis 8.6

`SET` a key, `GET` it N times, then `OBJECT FREQ` on both servers:

| GETs | Real Redis | myredis |
| --- | --- | --- |
| 0 | 5 | 5 |
| 10 | 6 | 7 |
| 100 | 10 | 10 |
| 1,000 | 19 | 18 |
| 10,000 | 59 | 47 |
| 100,000 | 149 | 158 |
| 1,000,000 | 255 | 255 |

The numbers wobble because each step is a coin flip. Both sides follow the same curve and both hit 255 at a million.

### Decisions

| Decision | Why | Redis does |
| --- | --- | --- |
| Reuse the 24-bit stamp: 16-bit minutes + 8-bit counter | No extra memory per key | Same (`robj->lru`) |
| Morris counter, log factor 10, start at 5 | 8 bits cover a million hits; new keys survive | Same defaults |
| Decay 1 per idle minute, applied lazily | No background work | Same (`lfu-decay-time 1`) |
| Pool score = 255 − counter | One pool for LRU and LFU | Same |
| Overwriting a key keeps its counter | A `SET` shouldn't reset popularity | Same (`dbSetValue` keeps `lru`) |

## Lesson 27: WATCH, optimistic locking

`MULTI`/`EXEC` (Lesson 17) runs commands back to back, but it can't say "only if nobody changed my key since I read it". Classic bug: two clients both read `balance = 100`, both write `balance − 10`, and one withdrawal disappears. `WATCH` fixes it without taking any locks:

```
client A: WATCH balance → GET (100) → MULTI → SET balance 90 → EXEC → (nil): retry!
client B:                    SET balance 50 ↑
                                            └─ marks A "dirty"
```

**Optimistic** means: assume nobody interferes, and detect it if they did. No client ever waits for another; the loser just retries. It's the same idea as compare-and-swap, or a version column in SQL.

### How it works

```
Store.watchers:  "balance" → {A, C}        (key → clients watching it)
                 "lock"    → {B}

any successful write to "balance"  ──► A.dirty = true, C.dirty = true
EXEC:  dirty? ──yes──► reply *-1 (nil array), run nothing
              └─no───► run the queue
```

- **Where do "writes" come from?** The command table now tags every command `READ` or `WRITE`, like Redis's `CMD_WRITE` flag. After a `WRITE` command succeeds (its reply isn't an error), `Eval` calls `store.signalModified(key)`. That's Redis's `signalModifiedKey()`.
- **A failed write doesn't count.** `LPUSH` on a string returns `WRONGTYPE`, nothing changed, so watchers stay clean.
- **Deletion counts, whatever the cause.** Expiry and eviction go through `Store.remove()`, which signals too.
- **A key that expires *between* WATCH and EXEC counts as changed**, even if nobody touched it and it hasn't been deleted yet. We remember which keys were alive at `WATCH` time and check them at `EXEC` (Redis 7 does the same).
- **Cleanup:** `EXEC`, `DISCARD`, `UNWATCH` and disconnecting all drop a client's watches, so the map never leaks.
- `WATCH` inside `MULTI` → `ERR WATCH inside MULTI is not allowed`, and the transaction carries on.

### Side by side with real Redis 8.6

The same two-client script went to both servers. All 19 replies were identical, including `*-1` for the cancelled `EXEC` and `*1 :51` for the one that went through.

| Decision | Why | Redis does |
| --- | --- | --- |
| Key → set of watching clients; mark dirty on write | O(1) per write, no polling | Same (`watched_keys` dict, `CLIENT_DIRTY_CAS`) |
| Signal after any successful `WRITE` command | One hook covers all 40+ write commands | Signals per command, only when something actually changed (`SADD` of an existing member doesn't) |
| Expired-since-WATCH counts as changed | A vanished key *is* a change | Same since 7.0 |

## Lesson 28: Incremental AOF, every write on disk before its reply

Until now the AOF was only written by a rewrite (`BGREWRITEAOF`) or at shutdown. A `kill -9`, an OOM kill or a power cut lost **everything since the last save**. Now every write is logged as it happens, like Redis's `appendonly yes`.

```
client ── SET k v ──► Eval ──► Store
                        │
                        └─► forAof(cmd) ──► aof buffer (in memory)
                                               │  end of this batch, BEFORE the reply is sent
                                               ▼
                                          write()  → the kernel has it  (survives a process crash)
                                               │  once a second, on a background thread
                                               ▼
                                          fsync()  → the disk has it    (survives a power cut)
```

### appendfsync: how much can you lose?

| Policy | fsync when | A process crash loses | A power cut loses | Speed |
| --- | --- | --- | --- | --- |
| `always` | Before every reply | nothing | nothing | slowest |
| `everysec` (default) | Once a second, background thread | nothing | ≤ ~1 second | fast |
| `no` | When the OS decides | nothing | up to ~30 s | fastest |

`CONFIG SET appendfsync always|everysec|no` switches it live. The key insight is that `write()` and `fsync()` are different promises. After `write()` the bytes are in the kernel's page cache, so the process can die and they still reach the disk. Only `fsync()` survives the machine dying.

**Proof:** 20,000 `INCR`s plus a list plus a hash, then `kill -9` (no shutdown hook, no save), then a restart. All 20,000 came back.

### What gets logged

- **Only writes that succeeded.** `GET` is never logged, and neither is `LPUSH` that got `WRONGTYPE`.
- **Relative times become absolute.** `SET k v EX 10` is logged as `SET k v PXAT <ms>` and `EXPIRE k 10` as `PEXPIREAT k <ms>`. Otherwise replaying tomorrow would restart every countdown (the Lesson 12 bug, at the command level).
- **Expiry and eviction are logged as `DEL`.** The store calls a listener when it removes a key on its own.
- **Transactions are wrapped in `MULTI` … `EXEC`**, so a crash can't replay half of one.
- **Replay doesn't re-log.** `Eval.setLoading(true)` while loading.

### A crash mid-write: the torn tail

```
…*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n*3\r\n$3\r\nSET\r\n$1\r\nx\r\n$5\r\nhal   ← power died here
                                       ▲ last complete command
```

On load we stop at the last complete command and **truncate the file there**. Otherwise the next append would land after garbage and corrupt the whole file. A `MULTI` without its `EXEC` is cut off the same way: all or nothing. Redis does this too (`aof-load-truncated yes`).

### Rewrites while writes keep coming

The file only grows (`INCR` ×1M = 1M lines for one number), so it still needs compacting. But a background rewrite takes time, and writes made *during* it must not be lost:

```
t0  BGREWRITEAOF: snapshot the store (loop thread)  ──► writer thread writes temp file
t1  SET a 1  ──► appended to the OLD file  +  copied into the rewrite buffer
t2  SET b 2  ──► same
t3  writer done ──► loop thread: append the rewrite buffer to temp, fsync, rename over the old file
```

That's exactly Redis's pre-7.0 "AOF rewrite buffer". **Auto-rewrite** kicks in when the file is ≥ 64 MB and has doubled since the last rewrite (`auto-aof-rewrite-min-size`, `auto-aof-rewrite-percentage 100`).

| Decision | Why | Redis does |
| --- | --- | --- |
| Flush the buffer at the end of each read batch, before replying | A client never sees OK for an unlogged write | Same (`flushAppendOnlyFile` in `beforeSleep`) |
| fsync on a background thread, ≤ 1/s | fsync can take tens of ms; the loop must not stall | Same (bio thread) |
| Log the effect (`PXAT`, `PEXPIREAT`, `DEL`), not the request | Replay must be deterministic | Same (`propagate` rewrites argv) |
| Truncate a torn tail / unfinished MULTI on load | Appending after garbage corrupts the file | Same (`aof-load-truncated`) |
| One file plus a rewrite buffer | Simple and complete | Redis 7: multi-part AOF (base + incr files + manifest), no buffer |

## Lesson 29: TYPE, EXISTS, KEYS, and arity at the front door

Small everyday commands, with two interesting bits.

- `TYPE key` → `string` / `list` / `set` / `zset` / `hash` / `none`. A HyperLogLog says `string` (it is one) and a geo key says `zset` (it is one). A bloom filter says `MBbloom--`, the module type name RedisBloom registers.
- `EXISTS k1 k2 k1` counts **every argument**, repeats included, so that's 2 if `k1` exists. It never touches the LRU clock.
- `KEYS pattern` walks **the whole keyspace**. It's O(n) and blocks the single thread, which is why production code uses `SCAN`.

### The glob matcher: a straight port of Redis's `stringmatchlen`

```
*        any run (even empty)        h*llo   → hllo, hello, heeeello
?        exactly one character       h?llo   → hello, hallo   (not hllo)
[ae]     one of                       h[ae]llo → hello, hallo
[^e]     none of                      h[^e]llo → hallo, hxllo
[a-c]    a range (reversed is fine)   [c-a] = [a-c]
\*       a literal *
```

**Differential test:** 30 awkward keys (`""`, `[`, `]`, `\`, `a*b`, …) × 41 awkward patterns (`[]]`, `[abc` unterminated, `**`, `a\`, …) against real Redis. **41/41 identical.** The port keeps Redis's `skipLongerMatches` trick: once a `*` fails to match any suffix, longer tries can't succeed either, so `a*a*a*a*a*a*b` against `aaaa…` fails fast instead of taking exponential time.

### Arity, checked once

Before, each command checked its own argument count, and `TYPE` with no arguments would have crashed. Now `Eval` checks the command table's arity before dispatching, like Redis's `processCommand`. That also fixed a wrong error: a 5-word `GEOSEARCH` used to say "exactly one of BYRADIUS and BYBOX", but real Redis says `wrong number of arguments` first.

## Lesson 30: Bloom filters, "definitely not" or "probably yes"

"Is this username taken? Have we already sent this email? Has this user seen this post?" A set answers exactly but stores every item. A **bloom filter** stores **bits**: about 1.2 MB for a million items at 1% error, whatever the items look like.

```
BF.ADD seen "apple":   hash "apple" k=7 ways → set those 7 bits
bits:  0 0 1 0 0 1 0 0 0 1 0 1 0 0 1 0 1 0 0 1 0 …
           ▲     ▲       ▲   ▲     ▲   ▲     ▲

BF.EXISTS seen "kiwi": check its 7 bits
   any bit 0  → "definitely not"     (never wrong)
   all bits 1 → "probably yes"       (wrong ~1% of the time: other items set them)
```

**No false negatives, ever. False positives at a rate you choose.** You can't delete (clearing a bit might erase someone else's), and you can't list the items.

### Sizing: the textbook formulas

```
bits per item  b = −ln(p) / (ln 2)²        p = 0.01 → 9.59 bits
hash count     k = ⌈ln 2 · b⌉              → 7
total bits     m = ⌈n · b⌉                 n = 1,000 → 9,586 bits
```

### 7 hashes for the price of 2 (Kirsch–Mitzenmacher)

```
a = MurmurHash64A(item, seed 0xc6a4a7935bd1e995)
b = MurmurHash64A(item, seed a)
bit i = (a + i·b) mod m        for i = 0 … k−1
```

Two real hashes simulate k independent ones with no measurable loss. We reuse the MurmurHash64A from HyperLogLog (Lesson 25).

### Scalable: when it fills up, grow a layer

A filter sized for 100 items with 1,000 in it would say "yes" to everything. RedisBloom stacks layers instead:

```
layer 1: capacity 100,  p = 1%      ← full
layer 2: capacity 200,  p = 0.5%    ← full        (expansion 2, error × 0.5)
layer 3: capacity 400,  p = 0.25%   ← full
layer 4: capacity 800,  p = 0.125%  ← new items go here
EXISTS checks every layer; the total error stays under 1% + 0.5% + 0.25% + … < 2%
```

Each new layer gets **twice the room and half the error**, so the total error is bounded by a geometric series. `NONSCALING` turns this off (`ERR non scaling filter is full`).

### Commands

`BF.RESERVE key error capacity [EXPANSION n] [NONSCALING]`, `BF.ADD`, `BF.MADD`, `BF.EXISTS`, `BF.MEXISTS`, `BF.CARD`, `BF.INFO`, plus `BF.SCANDUMP` / `BF.LOADCHUNK`. A filter can't be rebuilt from its items (it doesn't keep them), so the AOF rewrite saves its **bits** with `BF.LOADCHUNK`.

### Measured

Reserved for 1M items at 1%, then 1M emails added:

| | Result |
| --- | --- |
| False negatives (1M members checked) | **0** |
| False positives (100k strangers checked) | **0.96%** (target 1%) |
| Memory | **1.14 MB** |
| `BF.CARD` | 998,281: about 1,700 adds were themselves false positives and returned 0 |

The last row surprises people: `BF.CARD` counts **successful adds**, and an add of a new item can "fail" because the filter wrongly thinks it's already there.

| Decision | Why | RedisBloom does |
| --- | --- | --- |
| Scalable layers, expansion 2, error × 0.5 | Bounded total error as it grows | Same defaults |
| Double hashing with MurmurHash64A | k hashes for the cost of 2 | Same scheme and first seed |
| AOF saves bits via `BF.LOADCHUNK` | Items aren't stored, so they can't be replayed | Same idea; its chunk format differs |
| Verified with statistics, not bytes | No RedisBloom module on this machine to diff against | — |

## Lesson 31: Benchmarking against real Redis (and the bug it found)

`redis-benchmark` ships with Redis and speaks RESP, so it can hammer myredis exactly like Redis. Setup: both servers with the AOF on (`appendfsync everysec`), 50 clients, 300k requests per test, one JVM warmup run first. The full tables are in `docs/benchmarks-and-compatibility.md`.

```
                 one command per round trip        16 commands per round trip
GET    Redis ████████████████ 142k               ████████████████ 2.17M
     myredis ████████████████ 146k  (103%)       ████████          1.12M  (51%)
SET    Redis ████████████████ 170k               ████████████████ 1.19M
     myredis █████████         99k  (58%)        ██████▊           0.50M  (42%)
```

**How to read it:**
- **Without pipelining, the network round trip dominates**, so both servers look alike.
- **With pipelining you see the server itself.** There the JVM's allocations (a `String` per argument, a `byte[]` per reply) and our AOF encoding cost real throughput.
- **`PING` stays at 71% even pipelined**, so the event loop isn't what's slow.

### The bug: an "infinite hang" that was really O(n)

The first run seemed to hang forever on `LRANGE_100`. The steps that found it:
1. `jstack` showed the loop thread busy, not deadlocked.
2. Running the suite piece by piece pinned it on one test: **712 ops/s at 70 ms per call**.
3. Reading the code: `RedisList.range()` called `values()`, which decoded **all ~600,000 items** of the quicklist, then took 100.

```
before: decode every node ──► 600,000 Strings ──► subList(0, 100)
after:  walk nodes, skip by count ──► decode only node 1 ──► 100 Strings

node:   [ 0–1023 ][ 1024–2047 ][ 2048–3071 ] …
LRANGE 0 99 → only the first node is touched
```

After the fix: **74,553 ops/s, about 100× faster**, the same approach as Redis's `quicklistGetIteratorAtIdx`. A unit test now checks ranges across many nodes against the full list.

**A second find, by checking the doc's own claims:** the command-table rebuild in Lesson 27 had silently dropped `DISCARD`. It still worked, because it's routed before the table lookup, but the table was wrong. Counting commands against Redis's `COMMAND DOCS` caught it.

### Ready for anyone to run

- `mvn package` builds `target/myredis.jar` (the manifest names `Main`), so it starts with `java -jar target/myredis.jar`.
- Redis-style flags: `--port`, `--bind`, `--maxkeys` (default **no limit**; it used to be a hard-coded 100), `--maxmemory-policy`, `--appendfsync`, `--aof`. Bad values fail fast with a clear message.
- `scripts/benchmark.sh` reproduces the comparison.

### How far from Redis?

67 of Redis 8.6's 275 commands, plus 9 `BF.*`. That covers the everyday core: strings, lists, sets, hashes, sorted sets, expiry, transactions. Missing entirely: **Pub/Sub**, Streams, Lua scripting, bitmaps, blocking commands, replication, RDB, RESP3, and byte-based `maxmemory`.

**Q: Can we add Pub/Sub?**
Yes, and it's the most interesting gap, because it breaks our "reply to whoever asked" model:

```
today:      client A ──request──► loop ──reply──► client A        (always the sender)

pub/sub:    client B: SUBSCRIBE news       → B enters "subscribed mode"
            client A: PUBLISH news "hi"    → loop looks up channels["news"] = {B, C}
                                           → pushes ["message","news","hi"] to B and C
                                           → replies :2 to A
```

It needs:
- a `channel → subscribers` map, plus pattern subscriptions (`PSUBSCRIBE news.*`, which can reuse our `Glob` port)
- per-connection subscribed state (in RESP2 a subscribed client may only send (P)(UN)SUBSCRIBE, PING and QUIT)
- **writing to other clients' sockets**: each connection gets an output buffer, flushed when the socket is writable (`OP_WRITE`), so one slow subscriber can't stall the loop

Messages are fire-and-forget: a subscriber that's offline misses them. Redis Streams exist for when you need them kept.

| Decision | Why | Redis does |
| --- | --- | --- |
| Benchmark with `redis-benchmark`, AOF on for both | Same tool, same durability, a fair fight | — |
| Report unpipelined and pipelined numbers | Network-bound vs server-bound tell different stories | Redis docs do the same |
| `LRANGE` walks quicklist nodes | O(S+N), not O(size) | Same |
| `--maxkeys` defaults to no limit | A fresh install shouldn't evict at 100 keys | Redis default: no limit (`maxmemory 0`) |

## Lesson 32: Pub/Sub, or writing to a client that didn't ask

Until now every reply went back to whoever sent the command. Pub/Sub breaks that rule: `PUBLISH` from one client has to land on other clients' sockets.

```
client B: SUBSCRIBE news        ──►  channels["news"] = {B}       B is now in "subscribed mode"
client C: PSUBSCRIBE n*         ──►  patterns["n*"]   = {C}
client A: PUBLISH news "hi"     ──►  B gets  ["message",  "news", "hi"]
                                     C gets  ["pmessage", "n*", "news", "hi"]
                                     A gets  :2   (how many received it)
```

### The data structures

- **`PubSub`** keeps two indexes: `channel → subscribers` and `pattern → subscribers`.
- **`Subscriber`** is one per connection. It holds that client's own channels and patterns, so `UNSUBSCRIBE` with no arguments and disconnect cleanup are cheap.
- Pattern matching reuses `Glob` from Lesson 29. `PUBLISH` checks every pattern, so it costs O(subscribers + patterns), the same as Redis.
- Empty channels are removed from the map, so `PUBSUB CHANNELS` lists only live ones.

### Subscribed mode

Once a RESP2 client subscribes, it may only send `(P)SUBSCRIBE`, `(P)UNSUBSCRIBE`, `PING` (and `QUIT` / `RESET`). Anything else gets Redis's exact error. `PING` even changes shape: it returns `["pong", ""]` instead of `+PONG`, because a subscribed client's connection is now a stream of arrays.

Each reply carries the client's **running subscription count** (channels + patterns). When it reaches 0, the client is back to normal.

### The hard part: output buffers

Before, the loop wrote each reply with a spin loop (`while (hasRemaining) write`). That's fine when the client just asked and is reading. A subscriber might not be reading at all.

```
before:  read A ─► handle ─► write A until done           (blocks if A stops reading!)

after:   read A ─► handle ─► enqueue reply on A
                       └─► PUBLISH: enqueue message on B, C; mark B, C "awaiting flush"
         end of loop pass ─► write each awaiting socket as far as the kernel accepts
                             leftover? register OP_WRITE ─► the Selector wakes us when there's room
```

- **`Connection`** now has an output queue of `ByteBuffer`s and a byte count.
- **Non-blocking writes:** `write()` takes what the kernel buffer can hold and returns. Leftovers wait for `OP_WRITE`, so the loop never waits on a slow socket.
- **A limit:** if a subscriber falls more than **32 MB** behind, it's disconnected, like Redis's `client-output-buffer-limit pubsub 32mb`. Otherwise one stalled consumer would eat all the RAM.

**Tested:** a subscriber with a 4 KB receive buffer that never reads, flooded with 10 KB messages. After about 3,400 queued messages (32 MB) it was cut off, and a third client's `PING` was answered mid-flood. A re-run of the benchmark showed no slowdown for normal replies.

### Matched against real Redis

22 out of 22 steps were byte-identical to Redis 8.6, including the odd cases: `UNSUBSCRIBE` with nothing to leave (`[unsubscribe, nil, 0]`), `SUBSCRIBE` queued in `MULTI` and run at `EXEC`, and `PUBSUB NUMSUB` for a channel nobody watches.

**Q: Is a published message saved?**
No. Pub/Sub is fire-and-forget. Nothing goes to the AOF, and a subscriber that's offline misses it. If you need messages kept and replayed, that's what Redis Streams are for.

**Q: Why might a debugging session lie to you?**
During testing, the flood "never" triggered the limit. The bug was in my test: `$4\r\nflood` declares 4 bytes for a 5-byte word, so the client subscribed to `floo`. Lesson: check the reply to your own setup step before trusting the experiment.

| Decision | Why | Redis does |
| --- | --- | --- |
| Per-connection output queue + `OP_WRITE` | A slow reader can't stall the loop | Same (`clientReplyBlock` list + writable handler) |
| Disconnect subscribers 32 MB behind | Bounded memory per client | Same default hard limit for pubsub clients |
| Pub/Sub commands are READ and never logged | Messages aren't data | Same |
| Insertion order for `UNSUBSCRIBE` with no args | Predictable | Redis uses its dict's order; clients don't rely on it |

## Lesson 33: A differential fuzzer, or letting Redis grade our homework

Every test so far checked what *we* thought Redis does. A differential fuzzer checks what Redis *actually* does, on inputs nobody thought to try:

```
                      ┌──► Redis 8.6 ──► reply ──┐
random command ───────┤                          ├──► identical bytes?  ✔ next
(seeded, 8 shared     └──► myredis  ──► reply ──┘                       ✘ log the last N commands,
 keys, every type)                                                         reset both, keep going

every 250 commands ──► compare TYPE, OBJECT ENCODING and the full contents of every key
```

### Design choices

- **A tiny keyspace** (8 keys shared by every type), so commands constantly collide: `PFADD` on a set, `HINCRBY` on a string, `GEOPOS` on a list.
- **Values chosen to hit edges:** `+5`, `007`, `-0`, 2⁶³, `1e-5`, `inf`, empty strings, and 60–80 byte values that cross the 64-byte listpack limit.
- **Bulk pushes** of 100–600 items, to cross the listpack → quicklist / intset → hashtable / 128 / 512 thresholds.
- **Random truncation** of arguments to test arity errors, plus random `MULTI` blocks.
- **Seeded**, so `--seed 19` replays the exact same run.
- **Normalise only what Redis leaves unordered** (`SMEMBERS`, `HGETALL`, `KEYS`), and treat a positive `TTL` as just "positive". Everything else, error text included, must match byte for byte.

### What it found: 12 bugs in the first hour

The first run: **670 mismatches in 13 groups**. After the fixes: **50 seeds, 1,422,263 commands, 0 differences.**

The interesting ones:

**1. How Redis prints a double.** `ZSCORE` gave `1.0E-5` (Java) vs `0.00001` (Redis). Redis's `d2string` prints whole numbers below 2⁶² as integers, and everything else with `fpconv_dtoa`, a **Grisu2** implementation:

```
digits, K  = grisu2(value)          value ≈ digits × 10^K
plain      if K ≥ 0 and the exponent < digits + 7        1e17 → 100000000000000000
0.000ddd   if K < 0 and (K > -7 or exponent < 4)          1e-6 → 0.000001
d.ddde±x   otherwise                                      1e-7 → 1e-7, 1e20 → 1e+20
```

Grisu2 is fast, but **not always shortest**. For about 1 in 1,260 random doubles it prints one digit more than needed (`5.429980548011108E172` becomes `5.4299805480111077e+172`). Java's `Double.toString` is always shortest, so to match Redis we ported Grisu2 itself, including its table of 87 cached powers of ten. We compute that table exactly with `BigInteger` and check it against the published values. Then 200,000 random doubles printed identically.

**2. A compiler instruction.** `GEOPOS` differed in the 15th digit. It wasn't printing this time: the *number itself* differed. On Apple Silicon, clang compiles `min + x * scale` into a single **fused multiply-add** (one rounding instead of two). Java's `Math.fma` does the same, and all 6,000 coordinates now match.

```
Java:   t = x * scale  (round)  →  min + t  (round)     two roundings
clang:  fma(x, scale, min)                (round)        one rounding  ← Redis
```

**3. The HyperLogLog cache bytes.** Bytes 8–15 of a HyperLogLog cache its last count. When the count goes stale, Redis sets **only the top bit of byte 15**, and the old count stays in the other bytes. We rebuilt the header with zeros. The result was the same `PFCOUNT`, but different bytes on disk and over `GET`.

**4. Redis 8 changed a default.** `hash-max-listpack-entries` went from 128 to **512**. Our notes (Lesson 23) followed Redis 7.

**5. Lists decide once per push, and estimate.** Redis checks `listpack bytes + raw lengths of the new values > 8 KB` once per `RPUSH`. It ignores each entry's 2-byte overhead, so a listpack can end up slightly over 8 KB. Inside a quicklist, each insert assumes 8 extra bytes. Copying both estimates made the node boundaries identical.

**6. Undefined behaviour, observed.** A negative score converted to a `uint64` geohash is undefined in C. On ARM it becomes 0, so `GEOPOS` returns the south-west corner. Longitude exactly 180 makes the cell index 2²⁶, which spills into bit 53. Redis stores that score as is.

**The fuzzer caught my bugs too.** Its first run "hung" because my generator could drop *every* argument and send an empty command, which Redis silently ignores. Its first flood test was also wrong: I declared `$4` for the 5-byte word `flood`.

**One documented difference:** `APPEND` onto a HyperLogLog corrupts it. Redis edits sparse HyperLogLogs in place, so it can still `PFADD` into damaged bytes. We decode and re-encode, so we reject it. The fuzzer skips that case and reports how often.

**Q: Isn't matching a compiler's FMA overkill?**
For a server, yes: nobody depends on the 17th digit of a coordinate. For *proving* compatibility, no. Once the fuzzer reports zero differences, any future difference is a real regression, not noise we learned to ignore.

| Decision | Why | Redis does |
| --- | --- | --- |
| Differential fuzzing against a real `redis-server` | Tests what Redis does, not what we believe | — |
| Port Grisu2 rather than use `Double.toString` | Byte-identical floats, including its extra digits | `fpconv_dtoa` |
| `Math.fma` in geohash decoding | Matches clang's contraction on ARM64 | FMA via `-ffp-contract=on` |
| Skip `APPEND` onto HyperLogLogs in the fuzzer | A deliberate design difference (decode/re-encode) | Edits sparse bytes in place |

## Coming next

**Where we are against DiceDB.** Arpit's original series ends at its commit 14 (transactions) plus `cc5fd95` (background `BGREWRITEAOF`), and we've done both. After that, DiceDB's history turns into community add-ons (custom queues and stacks, bloom filters) in late 2022, then a ground-up rewrite with hundreds of commits from 2024. Neither is worth porting commit by commit, so from here on **myredis follows Redis itself**.

**Already beyond DiceDB at that point:** lists (listpack + quicklist), sets (intset + listpack + hashtable), sorted sets (listpack + skiplist), geospatial search, hashes with an incrementally rehashing dict, SDS string growth, HyperLogLog (byte-identical to Redis 8.6), approximated LRU and LFU with an eviction pool, `WATCH`, an incremental AOF that survives `kill -9`, `KEYS` with Redis's exact glob rules, scalable bloom filters, `EXECABORT`, `OBJECT IDLETIME`, graceful shutdown, and Grafana monitoring.

**The plan: done.**

| # | Lesson | Built on | The idea | Status |
| --- | --- | --- | --- | --- |
| 1 | `WATCH` | transactions | Optimistic locking: abort `EXEC` if a watched key changed | ✅ Lesson 27 |
| 2 | Incremental AOF | the AOF | Log every write as it happens (`appendfsync everysec`) | ✅ Lesson 28 |
| 3 | `TYPE`, `KEYS`, `EXISTS` | the keyspace | Small everyday commands we skipped | ✅ Lesson 29 |
| 4 | Bloom filters | — | The most interesting of DiceDB's community add-ons | ✅ Lesson 30 |

**Bigger Redis features we could add after that, if you want:** ~~Pub/Sub~~ (✅ Lesson 32), blocking commands (`BLPOP`, which reuses Pub/Sub's output queues), RDB snapshots (the binary dump file), Streams (`XADD`), and replication (a second server that copies the first).

## Decision log

Every choice where we did something different from DiceDB, or picked between real options. Newest first.

| Lesson | Decision | Why | DiceDB / Redis does |
| --- | --- | --- | --- |
| 33 | Differential fuzzer; port Grisu2; `Math.fma` for geohash; Redis 8's 512-field hashes | 1.42M random commands byte-identical to Redis 8.6 | Same as Redis (ARM64 build) |
| 32 | Pub/Sub with per-connection output queues and `OP_WRITE`; 32 MB subscriber limit | The server must write to clients that didn't ask, without ever blocking | Same as Redis |
| 31 | `LRANGE` walks quicklist nodes; jar + CLI flags; `--maxkeys` unlimited by default | Found by benchmarking: 712 → 74,553 ops/s | Same as Redis |
| 30 | Scalable bloom filter, double hashing, bits saved via `BF.LOADCHUNK` | Bounded error as it grows; items aren't kept | Same design as RedisBloom; its dump format differs |
| 29 | Port `stringmatchlen`; check arity before dispatch | 41/41 patterns identical to Redis; no crashes on short commands | Same as Redis |
| 28 | Append before reply, fsync ≤ 1/s on a thread, truncate torn tails, rewrite buffer | Survives `kill -9`; the loop never waits on the disk | Same as Redis ≤ 6; Redis 7 uses multi-part AOF |
| 27 | WATCH: key → watchers, dirty on any successful write | One hook for every write command | Redis signals only on actual change |
| 26 | LFU in the same 24 bits: Morris counter + lazy decay, shared eviction pool | No extra memory; one pool for both policies | Same as Redis 4.0+ |
| 25 | HyperLogLog: decode, update, re-encode; verified against real Redis | Simple to follow, identical bytes | Same format and estimator as Redis; edits sparse in place |
| 24 | SDS with greedy preallocation; APPEND copies embstr → raw | Amortised O(1) appends | Same as Redis |
| 23 | Own `Dict` with incremental rehashing for big hashes | `HashMap` resizes all at once and would block the loop | Same design as Redis `dict.c`. DiceDB: Go maps |
| 22 | Geohash score in a sorted set, 9-cell search + haversine | Same encoding and constants as Redis, verified against its docs | Same as Redis. DiceDB: no geo at this point |
| 21 | listpack → skiplist + hash map, spans for rank, p = 1/4 | Same structure and limits as Redis | Same as Redis. DiceDB: no sorted sets |
| 20 | intset → listpack → hashtable, byte-level intset with width upgrade | Same encodings and limits as Redis 7.2 | Same as Redis. DiceDB: no sets |
| 19 | Snapshot on the event loop, write on a background thread | The JVM cannot fork; no locks needed | Redis: fork + copy-on-write. DiceDB: raw fork syscall |
| 18 | Byte-level listpack + quicklist of listpacks (8 KB nodes) | Same layout and limits as Redis 7 | Same as Redis. DiceDB: no lists at this point |
| 17 | Command table with arity; queuing errors make EXEC abort | Never run a half-valid batch | Same as Redis. DiceDB: queues anything |
| 16 | Shutdown hook only sets a flag; the event loop saves and exits | One thread owns the store, so no locks | Same as Redis. DiceDB: atomic status + spin-wait |
| 15 | Sample 5 keys into a 16-slot pool, one round per eviction | Near-LRU quality with no extra memory per key | Same as Redis. DiceDB: one sample per batch |
| 15 | `RedisObject` became a class with a mutable LRU stamp | Reads update the stamp in place | Redis: `robj->lru` updated in place |
| 14 | Evict 40% of the limit at once, at least 1 key | Amortizes eviction; avoids rounding to 0 | DiceDB: same ratio. Redis: evicts until under `maxmemory` |
| 14 | `RandomKeySet` (renamed `ExpiringKeys`) tracks all keys too | O(1) random key for eviction | DiceDB: Go's random map order |
| 13 | An integer must round-trip exactly to get `int` | `007` and `+5` would come back as different bytes | Same as Redis (`string2ll`). DiceDB: Go's `ParseInt` accepts `+5` |
| 13 | `INCR` on a non-number gives Redis's own error text | Clients match on it | DiceDB: "operation not permitted on this encoding" |
| 13 | `INCR` checks for overflow | 2⁶³−1 + 1 must not wrap to a negative | DiceDB: wraps around silently |
| 13 | Added `OBJECT ENCODING` | Lets you see the encoding from `redis-cli` | DiceDB: not in this commit |
| 12 | AOF saves expiry as `PXAT <absolute ms>` | A restart must not reset a key's countdown | DiceDB: expiry not saved (TODO). Redis: rewrites as absolute `PEXPIREAT` |
| 12 | Write to a `.tmp` file, fsync, then atomic rename | A crash can't leave a half-written AOF | DiceDB: writes into the live file. Redis: temp file + rename |
| 12 | Replay the AOF at startup through `handle()` | Reuses the decoder and commands; data really survives restarts | DiceDB: this commit only writes |
| 12 | Rewrite runs on the event loop for now | Simple first; Java can't `fork()` | Redis: forked child process |
| 11 | Strings decoded as ISO-8859-1, not UTF-8 | Any byte round-trips exactly (binary safe) | Go strings are already plain bytes; Redis uses byte buffers (sds) |
| 11 | Skip blank lines between commands | `redis-cli --pipe` sends one; Redis ignores them | Same as Redis |
| 10 | Separate `IncompleteException` from protocol errors | Wait for more bytes vs drop garbage | Redis: same split inside its parser |
| 10 | 16 MB query buffer limit | One client can't use up all the RAM | Redis: `client-query-buffer-limit` (1 GB default) |
| 9 | Eviction counts keys (limit 5), not bytes | Easy to demo and test | Redis: `maxmemory` in bytes, default `noeviction` |
| 8 | `ExpiringKeys` (now `RandomKeySet`) list + index map for O(1) random key | Java `HashMap` iteration isn't random | DiceDB: relies on Go's random map order |
| 8 | Event loop wakes on a timer even when idle | Expiry must run with no traffic | DiceDB: `EpollWait(-1)` only wakes on traffic |
| 6 | Store an absolute deadline per value | One comparison to check; TTL is derived | Same idea as Redis |
| 6 | Inject `InstantSource` and `RandomGenerator` | Time and randomness are testable | DiceDB: calls the real clock directly |
| 5 | `java.nio.Selector` for the event loop | One portable API over epoll/kqueue | DiceDB: raw `epoll` syscalls (Linux only) |
| 3 | Copy Redis's exact error text | Clients and tests match on it | Same as Redis |
| 1 | Port 7379 | Never clashes with a real Redis on 6379 | Same as DiceDB |
