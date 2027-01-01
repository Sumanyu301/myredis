package com.myredis.core;

import java.util.ArrayList;
import java.util.List;

final class Geohash {

    static final double LONGITUDE_MIN = -180;
    static final double LONGITUDE_MAX = 180;
    static final double LATITUDE_MIN = -85.05112878;
    static final double LATITUDE_MAX = 85.05112878;
    static final int MAX_STEP = 26;
    static final double MERCATOR_MAX = 20037726.37;

    private static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

    record Cell(long bits, int step) {

        double lonWidth() {
            return (LONGITUDE_MAX - LONGITUDE_MIN) / (1L << step);
        }

        double latHeight() {
            return (LATITUDE_MAX - LATITUDE_MIN) / (1L << step);
        }

        double lonMin() {
            return Math.fma((double) oddBits(bits) / (1L << step), LONGITUDE_MAX - LONGITUDE_MIN, LONGITUDE_MIN);
        }

        double latMin() {
            return Math.fma((double) evenBits(bits) / (1L << step), LATITUDE_MAX - LATITUDE_MIN, LATITUDE_MIN);
        }

        double[] center() {
            double cells = 1L << step;
            long lonIndex = oddBits(bits);
            long latIndex = evenBits(bits);
            double lonScale = LONGITUDE_MAX - LONGITUDE_MIN;
            double latScale = LATITUDE_MAX - LATITUDE_MIN;
            double lonMin = Math.fma(lonIndex / cells, lonScale, LONGITUDE_MIN);
            double lonMax = Math.fma((lonIndex + 1) / cells, lonScale, LONGITUDE_MIN);
            double latMin = Math.fma(latIndex / cells, latScale, LATITUDE_MIN);
            double latMax = Math.fma((latIndex + 1) / cells, latScale, LATITUDE_MIN);
            double lon = Math.min(LONGITUDE_MAX, Math.max(LONGITUDE_MIN, (lonMin + lonMax) / 2));
            double lat = Math.min(LATITUDE_MAX, Math.max(LATITUDE_MIN, (latMin + latMax) / 2));
            return new double[]{lon, lat};
        }

        long minScore() {
            return bits << (2 * (MAX_STEP - step));
        }

        long maxScoreExclusive() {
            return (bits + 1) << (2 * (MAX_STEP - step));
        }
    }

    private Geohash() {
    }

    static boolean isValid(double lon, double lat) {
        return lon >= LONGITUDE_MIN && lon <= LONGITUDE_MAX && lat >= LATITUDE_MIN && lat <= LATITUDE_MAX;
    }

    static long encode(double lon, double lat) {
        return cell(lon, lat, MAX_STEP).bits();
    }

    static Cell cell(double lon, double lat, int step) {
        return new Cell(interleave(
                offset(lat, LATITUDE_MIN, LATITUDE_MAX, step),
                offset(lon, LONGITUDE_MIN, LONGITUDE_MAX, step)), step);
    }

    static long bitsOf(double score) {
        if (!(score > 0)) {
            return 0;
        }
        if (score >= 0x1p64) {
            return -1L;
        }
        if (score >= 0x1p63) {
            return (long) (score - 0x1p63) | Long.MIN_VALUE;
        }
        return (long) score;
    }

    static double[] decode(long score) {
        return new Cell(score, MAX_STEP).center();
    }

    static String toBase32(long score) {
        double[] lonLat = decode(score);
        long bits = interleave(
                offset(lonLat[1], -90, 90, MAX_STEP),
                offset(lonLat[0], LONGITUDE_MIN, LONGITUDE_MAX, MAX_STEP));
        StringBuilder hash = new StringBuilder(11);
        for (int i = 0; i < 11; i++) {
            int index = i == 10 ? 0 : (int) ((bits >>> (52 - (i + 1) * 5)) & 0x1F);
            hash.append(BASE32.charAt(index));
        }
        return hash.toString();
    }

    static int stepForRadius(double radiusMeters, double lat) {
        if (radiusMeters == 0) {
            return MAX_STEP;
        }
        int step = 1;
        while (radiusMeters < MERCATOR_MAX) {
            radiusMeters *= 2;
            step++;
        }
        step -= 2;
        if (lat > 66 || lat < -66) {
            step--;
            if (lat > 80 || lat < -80) {
                step--;
            }
        }
        return Math.max(1, Math.min(MAX_STEP, step));
    }

    static List<Cell> cellAndNeighbours(Cell center) {
        List<Cell> cells = new ArrayList<>(9);
        double[] mid = center.center();
        for (int dLat = -1; dLat <= 1; dLat++) {
            for (int dLon = -1; dLon <= 1; dLon++) {
                double lat = mid[1] + dLat * center.latHeight();
                double lon = mid[0] + dLon * center.lonWidth();
                if (lat < LATITUDE_MIN || lat > LATITUDE_MAX) {
                    continue;
                }
                if (lon > LONGITUDE_MAX) {
                    lon -= 360;
                } else if (lon < LONGITUDE_MIN) {
                    lon += 360;
                }
                Cell cell = cell(lon, lat, center.step());
                if (!cells.contains(cell)) {
                    cells.add(cell);
                }
            }
        }
        return cells;
    }

    private static long offset(double value, double min, double max, int step) {
        return (long) ((value - min) / (max - min) * (1L << step));
    }

    private static long interleave(long evenSource, long oddSource) {
        long bits = 0;
        for (int i = 0; i < 32; i++) {
            bits |= ((evenSource >>> i) & 1L) << (2 * i);
            bits |= ((oddSource >>> i) & 1L) << (2 * i + 1);
        }
        return bits;
    }

    private static long evenBits(long bits) {
        long out = 0;
        for (int i = 0; i < 32; i++) {
            out |= ((bits >>> (2 * i)) & 1L) << i;
        }
        return out;
    }

    private static long oddBits(long bits) {
        return evenBits(bits >>> 1);
    }
}
