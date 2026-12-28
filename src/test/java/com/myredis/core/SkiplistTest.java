package com.myredis.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkiplistTest {

    private static final Comparator<Skiplist.Entry> ORDER =
            Comparator.comparingDouble(Skiplist.Entry::score).thenComparing(Skiplist.Entry::member);

    @Test
    void itStaysSortedAndRanksMatchASlowReferenceThroughRandomInsertsAndDeletes() {
        Random random = new Random(7);
        Skiplist skiplist = new Skiplist(new Random(1));
        TreeSet<Skiplist.Entry> reference = new TreeSet<>(ORDER);

        for (int step = 0; step < 5_000; step++) {
            Skiplist.Entry entry = new Skiplist.Entry("m" + random.nextInt(800), random.nextInt(200));
            if (random.nextInt(3) == 0 && !reference.isEmpty()) {
                Skiplist.Entry victim = new ArrayList<>(reference).get(random.nextInt(reference.size()));
                assertTrue(skiplist.delete(victim.member(), victim.score()));
                reference.remove(victim);
            } else if (reference.add(entry)) {
                skiplist.insert(entry.member(), entry.score());
            }
        }

        List<Skiplist.Entry> expected = new ArrayList<>(reference);
        assertEquals(expected, skiplist.entries());
        for (int rank = 0; rank < expected.size(); rank += 37) {
            Skiplist.Entry entry = expected.get(rank);
            assertEquals(rank, skiplist.rank(entry.member(), entry.score()));
            assertEquals(List.of(entry), skiplist.rangeByRank(rank, rank));
        }
    }

    @Test
    void levelsStayLogarithmic() {
        Skiplist skiplist = new Skiplist(new Random(3));
        for (int i = 0; i < 100_000; i++) {
            skiplist.insert("m" + i, i);
        }
        assertTrue(skiplist.level() <= 14, "level was " + skiplist.level());
        assertEquals(99_999, skiplist.rank("m99999", 99_999));
    }

    @Test
    void rangeByScoreRespectsInclusiveAndExclusiveEnds() {
        Skiplist skiplist = new Skiplist(new Random(5));
        for (int i = 1; i <= 5; i++) {
            skiplist.insert("m" + i, i);
        }

        assertEquals(List.of("m2", "m3", "m4"), members(skiplist.rangeByScore(ScoreRange.parse("2", "4"))));
        assertEquals(List.of("m3"), members(skiplist.rangeByScore(ScoreRange.parse("(2", "(4"))));
        assertEquals(5, skiplist.rangeByScore(ScoreRange.parse("-inf", "+inf")).size());
        assertFalse(skiplist.delete("m3", 99));
    }

    private static List<String> members(List<Skiplist.Entry> entries) {
        return entries.stream().map(Skiplist.Entry::member).toList();
    }
}
