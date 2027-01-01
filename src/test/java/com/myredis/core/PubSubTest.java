package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PubSubTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Path aofPath = aofDir.resolve("pubsub-" + System.nanoTime() + ".aof");
    private final Aof aof = new Aof(aofPath, Runnable::run);
    private final Eval eval = new Eval(store, clock, aof);
    private final Client alice = new Client();
    private final Client bob = new Client();
    private final Client carol = new Client();

    @Test
    void subscribeRepliesOncePerChannelWithTheRunningCount() {
        assertEquals("*3\r\n$9\r\nsubscribe\r\n$4\r\nnews\r\n:1\r\n*3\r\n$9\r\nsubscribe\r\n$5\r\nsport\r\n:2\r\n",
                alice.run("SUBSCRIBE", "news", "sport"));
        assertEquals("*3\r\n$9\r\nsubscribe\r\n$4\r\nnews\r\n:2\r\n", alice.run("SUBSCRIBE", "news"));
    }

    @Test
    void publishReachesEverySubscriberAndCountsThem() {
        alice.run("SUBSCRIBE", "news");
        bob.run("SUBSCRIBE", "news");

        assertEquals(":2\r\n", carol.run("PUBLISH", "news", "hi"));

        String message = "*3\r\n$7\r\nmessage\r\n$4\r\nnews\r\n$2\r\nhi\r\n";
        assertEquals(message, alice.inbox());
        assertEquals(message, bob.inbox());
        assertEquals("", carol.inbox());
    }

    @Test
    void publishingToAChannelNobodyWatchesReachesNoOne() {
        assertEquals(":0\r\n", carol.run("PUBLISH", "empty", "hello"));
    }

    @Test
    void aPatternSubscriberGetsAPmessageAlongsideTheDirectOne() {
        alice.run("SUBSCRIBE", "news");
        alice.run("PSUBSCRIBE", "n*");

        assertEquals(":2\r\n", bob.run("PUBLISH", "news", "hi"));

        assertEquals("*3\r\n$7\r\nmessage\r\n$4\r\nnews\r\n$2\r\nhi\r\n"
                + "*4\r\n$8\r\npmessage\r\n$2\r\nn*\r\n$4\r\nnews\r\n$2\r\nhi\r\n", alice.inbox());
    }

    @Test
    void subscribedClientsMayOnlySendSubscriptionCommandsAndPing() {
        alice.run("SUBSCRIBE", "news");

        assertEquals("-ERR Can't execute 'get': only (P|S)SUBSCRIBE / (P|S)UNSUBSCRIBE / PING / QUIT / RESET "
                + "are allowed in this context\r\n", alice.run("GET", "k"));
        assertEquals("*2\r\n$4\r\npong\r\n$0\r\n\r\n", alice.run("PING"));
        assertEquals("*2\r\n$4\r\npong\r\n$1\r\nx\r\n", alice.run("PING", "x"));
    }

    @Test
    void unsubscribingFromEverythingLeavesSubscribedMode() {
        alice.run("SUBSCRIBE", "news", "sport");
        alice.run("PSUBSCRIBE", "n*");

        assertEquals("*3\r\n$11\r\nunsubscribe\r\n$4\r\nnews\r\n:2\r\n"
                + "*3\r\n$11\r\nunsubscribe\r\n$5\r\nsport\r\n:1\r\n", alice.run("UNSUBSCRIBE"));
        assertEquals("*3\r\n$12\r\npunsubscribe\r\n$2\r\nn*\r\n:0\r\n", alice.run("PUNSUBSCRIBE"));
        assertEquals("$-1\r\n", alice.run("GET", "k"));
    }

    @Test
    void unsubscribeWithNothingToLeaveRepliesWithANilChannel() {
        assertEquals("*3\r\n$11\r\nunsubscribe\r\n$-1\r\n:0\r\n", alice.run("UNSUBSCRIBE"));
        assertEquals("*3\r\n$12\r\npunsubscribe\r\n$-1\r\n:0\r\n", alice.run("PUNSUBSCRIBE"));
    }

    @Test
    void pubsubIntrospectionCountsChannelsSubscribersAndPatterns() {
        alice.run("SUBSCRIBE", "news");
        bob.run("SUBSCRIBE", "news", "sport");
        bob.run("PSUBSCRIBE", "n*");

        assertEquals("*1\r\n$5\r\nsport\r\n", carol.run("PUBSUB", "CHANNELS", "s*"));
        assertEquals("*4\r\n$4\r\nnews\r\n:2\r\n$4\r\nnone\r\n:0\r\n", carol.run("PUBSUB", "NUMSUB", "news", "none"));
        assertEquals(":1\r\n", carol.run("PUBSUB", "NUMPAT"));
        assertEquals("-ERR unknown subcommand 'NOPE'. Try PUBSUB HELP.\r\n", carol.run("PUBSUB", "NOPE"));
    }

    @Test
    void aDisconnectedClientStopsReceivingAndLeavesNoTrace() {
        alice.run("SUBSCRIBE", "news");
        alice.run("PSUBSCRIBE", "n*");

        eval.forget(alice.subscriber);

        assertEquals(":0\r\n", bob.run("PUBLISH", "news", "hi"));
        assertEquals("*0\r\n", bob.run("PUBSUB", "CHANNELS"));
        assertEquals(":0\r\n", bob.run("PUBSUB", "NUMPAT"));
    }

    @Test
    void subscribeInsideMultiRunsAtExec() {
        alice.run("MULTI");
        assertEquals("+QUEUED\r\n", alice.run("SUBSCRIBE", "x"));
        assertEquals("*1\r\n*3\r\n$9\r\nsubscribe\r\n$1\r\nx\r\n:1\r\n", alice.run("EXEC"));
        assertEquals(":1\r\n", bob.run("PUBLISH", "x", "hi"));
    }

    @Test
    void publishIsNeverWrittenToTheAof() throws Exception {
        alice.run("SUBSCRIBE", "news");
        bob.run("PUBLISH", "news", "hi");
        aof.flush();

        assertEquals(0, Files.exists(aofPath) ? Files.size(aofPath) : 0);
    }

    private final class Client {
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final Transaction transaction = new Transaction();
        private final Subscriber subscriber = new Subscriber(received::writeBytes);

        String run(String... tokens) {
            byte[] reply = eval.evalAndRespond(RedisCmd.fromTokens(List.of(tokens)), transaction, subscriber);
            return new String(reply, ISO_8859_1);
        }

        String inbox() {
            String messages = received.toString(ISO_8859_1);
            received.reset();
            return messages;
        }
    }
}
