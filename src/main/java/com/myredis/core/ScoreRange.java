package com.myredis.core;

record ScoreRange(double min, boolean minExclusive, double max, boolean maxExclusive) {

    boolean isBelow(double score) {
        return minExclusive ? score <= min : score < min;
    }

    boolean isAbove(double score) {
        return maxExclusive ? score >= max : score > max;
    }

    boolean contains(double score) {
        return !isBelow(score) && !isAbove(score);
    }

    static ScoreRange parse(String min, String max) {
        boolean minExclusive = min.startsWith("(");
        boolean maxExclusive = max.startsWith("(");
        return new ScoreRange(
                Scores.parse(minExclusive ? min.substring(1) : min), minExclusive,
                Scores.parse(maxExclusive ? max.substring(1) : max), maxExclusive);
    }
}
