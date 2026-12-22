# Build Your Own Redis in Java

Last updated: 2026-12-22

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

## Coming next

The next lessons follow DiceDB's commit order. Each one gets written up here once it's built.

| Next lesson | DiceDB commit | The idea |
| --- | --- | --- |
| INFO and allkeys-random | 38f156a | Report key counts, and evict a random key instead of "first" |
| Approximated LRU | a37c5f2 | Evict the least recently used key from a small random sample, the way Redis does it, instead of keeping a full LRU list |
| Graceful shutdown | 0b848b8 | Catch Ctrl+C (SIGINT/SIGTERM), finish the current command, save, then exit |
| Transactions | d284bd0 | `MULTI` / `EXEC` / `DISCARD`: queue commands and run them as one atomic block |

## Decision log

Every choice where we did something different from DiceDB, or picked between real options. Newest first.

| Lesson | Decision | Why | DiceDB / Redis does |
| --- | --- | --- | --- |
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
| 8 | `ExpiringKeys` list + index map for O(1) random key | Java `HashMap` iteration isn't random | DiceDB: relies on Go's random map order |
| 8 | Event loop wakes on a timer even when idle | Expiry must run with no traffic | DiceDB: `EpollWait(-1)` only wakes on traffic |
| 6 | Store an absolute deadline per value | One comparison to check; TTL is derived | Same idea as Redis |
| 6 | Inject `InstantSource` and `RandomGenerator` | Time and randomness are testable | DiceDB: calls the real clock directly |
| 5 | `java.nio.Selector` for the event loop | One portable API over epoll/kqueue | DiceDB: raw `epoll` syscalls (Linux only) |
| 3 | Copy Redis's exact error text | Clients and tests match on it | Same as Redis |
| 1 | Port 7379 | Never clashes with a real Redis on 6379 | Same as DiceDB |
