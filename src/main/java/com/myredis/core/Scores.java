package com.myredis.core;

import java.util.Locale;

final class Scores {

    private Scores() {
    }

    static double parse(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        double score = switch (lower) {
            case "inf", "+inf" -> Double.POSITIVE_INFINITY;
            case "-inf" -> Double.NEGATIVE_INFINITY;
            default -> {
                if (lower.contains("n") || lower.contains("x") || lower.endsWith("d") || lower.endsWith("f")) {
                    throw new NumberFormatException(text);
                }
                yield Double.parseDouble(text);
            }
        };
        if (Double.isNaN(score)) {
            throw new NumberFormatException(text);
        }
        return score;
    }

    static String format(double score) {
        if (score == Double.POSITIVE_INFINITY) {
            return "inf";
        }
        if (score == Double.NEGATIVE_INFINITY) {
            return "-inf";
        }
        if (score == Math.rint(score) && Math.abs(score) < 1e17) {
            return Long.toString((long) score);
        }
        return Double.toString(score);
    }
}
