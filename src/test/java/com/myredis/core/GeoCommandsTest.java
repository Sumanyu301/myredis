package com.myredis.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeoCommandsTest {

    @TempDir
    static Path aofDir;

    private final ManualClock clock = new ManualClock();
    private final Store store = new Store(clock, new Random(42), Integer.MAX_VALUE, EvictionPolicy.ALLKEYS_LRU, 0.40);
    private final Eval eval = new Eval(store, clock, new Aof(aofDir.resolve("geo.aof"), Runnable::run));

    @Test
    void geoaddStoresAGeohashAsTheSortedSetScoreExactlyLikeRedis() {
        assertEquals(":2\r\n", sicily());
        assertEquals("$16\r\n3479099956230698\r\n", run("ZSCORE", "Sicily", "Palermo"));
        assertEquals("$16\r\n3479447370796909\r\n", run("ZSCORE", "Sicily", "Catania"));
        assertEquals("$8\r\nlistpack\r\n", run("OBJECT", "ENCODING", "Sicily"));
    }

    @Test
    void geodistMatchesTheRedisDocs() {
        sicily();
        assertEquals("$11\r\n166274.1516\r\n", run("GEODIST", "Sicily", "Palermo", "Catania"));
        assertEquals("$8\r\n166.2742\r\n", run("GEODIST", "Sicily", "Palermo", "Catania", "km"));
        assertEquals("$-1\r\n", run("GEODIST", "Sicily", "Palermo", "Atlantis"));
    }

    @Test
    void geohashMatchesTheRedisDocs() {
        sicily();
        assertEquals("*2\r\n$11\r\nsqc8b49rny0\r\n$11\r\nsqdtr74hyu0\r\n", run("GEOHASH", "Sicily", "Palermo", "Catania"));
    }

    @Test
    void geoposReturnsTheCentreOfTheCellNotTheExactInput() {
        sicily();
        String reply = run("GEOPOS", "Sicily", "Palermo", "Atlantis");
        assertTrue(reply.startsWith("*2\r\n*2\r\n$18\r\n13.361389338970184\r\n$18\r\n38.115556395496299\r\n"), reply);
        assertTrue(reply.endsWith("*-1\r\n"), reply);
    }

    @Test
    void geosearchByRadiusMatchesTheRedisDocs() {
        sicily();
        run("GEOADD", "Sicily", "12.758489", "38.788135", "edge1", "17.241510", "38.788135", "edge2");

        assertEquals("*2\r\n*2\r\n$7\r\nCatania\r\n$7\r\n56.4413\r\n*2\r\n$7\r\nPalermo\r\n$8\r\n190.4424\r\n",
                run("GEOSEARCH", "Sicily", "FROMLONLAT", "15", "37", "BYRADIUS", "200", "km", "ASC", "WITHDIST"));
        assertEquals("*4\r\n$7\r\nCatania\r\n$7\r\nPalermo\r\n$5\r\nedge2\r\n$5\r\nedge1\r\n",
                run("GEOSEARCH", "Sicily", "FROMLONLAT", "15", "37", "BYBOX", "400", "400", "km", "ASC"));
        assertEquals("*1\r\n$7\r\nCatania\r\n",
                run("GEOSEARCH", "Sicily", "FROMMEMBER", "Palermo", "BYRADIUS", "200", "km", "DESC", "COUNT", "1"));
    }

    @Test
    void geosearchFindsExactlyThePointsInsideTheCircleAcrossManyRandomPoints() {
        Random random = new Random(11);
        List<String> args = new ArrayList<>(List.of("city"));
        List<double[]> points = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            double lon = 55.0 + random.nextDouble() * 0.6;
            double lat = 25.0 + random.nextDouble() * 0.4;
            points.add(new double[]{lon, lat});
            args.add(Double.toString(lon));
            args.add(Double.toString(lat));
            args.add("p" + i);
        }
        eval.evalAndRespond(new RedisCmd("GEOADD", args));

        int expected = 0;
        for (double[] point : points) {
            double[] stored = Geohash.decode(Geohash.encode(point[0], point[1]));
            if (Geo.distance(55.3, 25.2, stored[0], stored[1]) <= 7_000) {
                expected++;
            }
        }
        String reply = run("GEOSEARCH", "city", "FROMLONLAT", "55.3", "25.2", "BYRADIUS", "7", "km");
        assertTrue(expected > 100);
        assertEquals("*" + expected + "\r\n", reply.substring(0, reply.indexOf("\r\n") + 2));
    }

    @Test
    void badInputIsRejectedLikeRedis() {
        assertEquals("-ERR invalid longitude,latitude pair 200.000000,10.000000\r\n", run("GEOADD", "g", "200", "10", "x"));
        assertEquals("-ERR invalid longitude,latitude pair 10.000000,86.000000\r\n", run("GEOADD", "g", "10", "86", "x"));
        sicily();
        assertEquals("-ERR unsupported unit provided. please use M, KM, FT, MI\r\n", run("GEODIST", "Sicily", "Palermo", "Catania", "yards"));
        assertEquals("-ERR exactly one of BYRADIUS and BYBOX can be specified for GEOSEARCH\r\n", run("GEOSEARCH", "Sicily", "FROMMEMBER", "Palermo", "ASC", "COUNT", "1"));
        assertEquals("-ERR wrong number of arguments for 'geosearch' command\r\n", run("GEOSEARCH", "Sicily", "FROMMEMBER", "Palermo", "ASC"));
        assertEquals("-ERR could not decode requested zset member\r\n", run("GEOSEARCH", "Sicily", "FROMMEMBER", "Atlantis", "BYRADIUS", "1", "km"));
        run("SET", "s", "v");
        assertEquals("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n", run("GEOADD", "s", "1", "1", "x"));
    }

    private String sicily() {
        return run("GEOADD", "Sicily", "13.361389", "38.115556", "Palermo", "15.087269", "37.502669", "Catania");
    }

    private String run(String cmd, String... args) {
        return new String(eval.evalAndRespond(new RedisCmd(cmd, List.of(args))), ISO_8859_1);
    }
}
