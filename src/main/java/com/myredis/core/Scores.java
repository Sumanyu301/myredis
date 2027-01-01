package com.myredis.core;

import java.util.Locale;

final class Scores {

    private static final double INTEGER_PRINTING_LIMIT = (double) (Long.MAX_VALUE / 2);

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
        if (score == 0) {
            return 1 / score < 0 ? "-0" : "0";
        }
        if (Math.abs(score) <= INTEGER_PRINTING_LIMIT && score == Math.rint(score)) {
            return Long.toString((long) score);
        }
        return Fpconv.dtoa(score);
    }
}
