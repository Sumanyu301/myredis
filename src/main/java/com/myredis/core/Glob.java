package com.myredis.core;

final class Glob {

    private Glob() {
    }

    static boolean matches(String pattern, String text) {
        return match(pattern, 0, text, 0, new boolean[1]);
    }

    private static boolean match(String pattern, int p, String text, int t, boolean[] skipLongerMatches) {
        int patternEnd = pattern.length();
        int textEnd = text.length();
        while (p < patternEnd && t < textEnd) {
            char c = pattern.charAt(p);
            switch (c) {
                case '*' -> {
                    while (p + 1 < patternEnd && pattern.charAt(p + 1) == '*') {
                        p++;
                    }
                    if (p + 1 == patternEnd) {
                        return true;
                    }
                    while (t < textEnd) {
                        if (match(pattern, p + 1, text, t, skipLongerMatches)) {
                            return true;
                        }
                        if (skipLongerMatches[0]) {
                            return false;
                        }
                        t++;
                    }
                    skipLongerMatches[0] = true;
                    return false;
                }
                case '?' -> t++;
                case '[' -> {
                    p++;
                    boolean negate = p < patternEnd && pattern.charAt(p) == '^';
                    if (negate) {
                        p++;
                    }
                    boolean matched = false;
                    char current = text.charAt(t);
                    while (true) {
                        if (p >= patternEnd) {
                            p--;
                            break;
                        }
                        char k = pattern.charAt(p);
                        if (k == '\\' && p + 1 < patternEnd) {
                            p++;
                            if (pattern.charAt(p) == current) {
                                matched = true;
                            }
                        } else if (k == ']') {
                            break;
                        } else if (p + 2 < patternEnd && pattern.charAt(p + 1) == '-') {
                            char start = k;
                            char end = pattern.charAt(p + 2);
                            if (start > end) {
                                char swap = start;
                                start = end;
                                end = swap;
                            }
                            p += 2;
                            if (current >= start && current <= end) {
                                matched = true;
                            }
                        } else if (k == current) {
                            matched = true;
                        }
                        p++;
                    }
                    if (negate) {
                        matched = !matched;
                    }
                    if (!matched) {
                        return false;
                    }
                    t++;
                }
                case '\\' -> {
                    if (p + 1 < patternEnd) {
                        p++;
                    }
                    if (pattern.charAt(p) != text.charAt(t)) {
                        return false;
                    }
                    t++;
                }
                default -> {
                    if (c != text.charAt(t)) {
                        return false;
                    }
                    t++;
                }
            }
            p++;
            if (t == textEnd) {
                while (p < patternEnd && pattern.charAt(p) == '*') {
                    p++;
                }
                break;
            }
        }
        return p == patternEnd && t == textEnd;
    }
}
