package com.myredis.core;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class Geo {

    static final double EARTH_RADIUS_METERS = 6372797.560856;

    record Hit(String member, long score, double distanceMeters) {
    }

    sealed interface Shape permits Radius, Box {
    }

    record Radius(double meters) implements Shape {
    }

    record Box(double widthMeters, double heightMeters) implements Shape {
    }

    private Geo() {
    }

    static double distance(double lon1, double lat1, double lon2, double lat2) {
        double lat1r = Math.toRadians(lat1);
        double lat2r = Math.toRadians(lat2);
        double u = Math.sin((lat2r - lat1r) / 2);
        double v = Math.sin(Math.toRadians(lon2 - lon1) / 2);
        return 2.0 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(u * u + Math.cos(lat1r) * Math.cos(lat2r) * v * v));
    }

    static double unitToMeters(String unit) {
        return switch (unit.toLowerCase(Locale.ROOT)) {
            case "m" -> 1;
            case "km" -> 1000;
            case "ft" -> 0.3048;
            case "mi" -> 1609.34;
            default -> throw new IllegalArgumentException(unit);
        };
    }

    static String formatDistance(double meters, double unitMeters) {
        return String.format(Locale.ROOT, "%.4f", meters / unitMeters);
    }

    static String formatCoordinate(double value) {
        return new BigDecimal(value).round(new MathContext(17)).stripTrailingZeros().toPlainString();
    }

    static List<Hit> search(RedisSortedSet zset, double lon, double lat, Shape shape) {
        double[] box = boundingBox(lon, lat, shape);
        double reach = shape instanceof Radius r ? r.meters() : Math.max(((Box) shape).widthMeters(), ((Box) shape).heightMeters());
        int step = Geohash.stepForRadius(reach, lat);
        Geohash.Cell center = Geohash.cell(lon, lat, step);
        if (step > 1 && !neighboursCover(center, box)) {
            center = Geohash.cell(lon, lat, step - 1);
        }
        List<Hit> hits = new ArrayList<>();
        for (Geohash.Cell cell : Geohash.cellAndNeighbours(center)) {
            ScoreRange range = new ScoreRange(cell.minScore(), false, cell.maxScoreExclusive(), true);
            for (Skiplist.Entry entry : zset.rangeByScore(range)) {
                long score = (long) entry.score();
                double[] position = Geohash.decode(score);
                double distance = distance(lon, lat, position[0], position[1]);
                if (isInside(shape, lon, lat, position, distance)) {
                    hits.add(new Hit(entry.member(), score, distance));
                }
            }
        }
        return hits;
    }

    static void sortByDistance(List<Hit> hits, boolean descending) {
        Comparator<Hit> byDistance = Comparator.comparingDouble(Hit::distanceMeters);
        hits.sort(descending ? byDistance.reversed() : byDistance);
    }

    private static boolean isInside(Shape shape, double lon, double lat, double[] position, double distance) {
        if (shape instanceof Radius radius) {
            return distance <= radius.meters();
        }
        Box box = (Box) shape;
        double latDistance = distance(lon, position[1], lon, lat);
        double lonDistance = distance(position[0], position[1], lon, position[1]);
        return latDistance <= box.heightMeters() / 2 && lonDistance <= box.widthMeters() / 2;
    }

    private static double[] boundingBox(double lon, double lat, Shape shape) {
        double halfHeight = shape instanceof Radius r ? r.meters() : ((Box) shape).heightMeters() / 2;
        double halfWidth = shape instanceof Radius r ? r.meters() : ((Box) shape).widthMeters() / 2;
        double latDelta = Math.toDegrees(halfHeight / EARTH_RADIUS_METERS);
        double lonDeltaTop = Math.toDegrees(halfWidth / EARTH_RADIUS_METERS / Math.cos(Math.toRadians(lat + latDelta)));
        double lonDeltaBottom = Math.toDegrees(halfWidth / EARTH_RADIUS_METERS / Math.cos(Math.toRadians(lat - latDelta)));
        double lonDelta = lat < 0 ? lonDeltaBottom : lonDeltaTop;
        return new double[]{lon - lonDelta, lat - latDelta, lon + lonDelta, lat + latDelta};
    }

    private static boolean neighboursCover(Geohash.Cell center, double[] box) {
        double lonMin = center.lonMin();
        double latMin = center.latMin();
        return latMin + 2 * center.latHeight() >= box[3]
                && latMin - center.latHeight() <= box[1]
                && lonMin + 2 * center.lonWidth() >= box[2]
                && lonMin - center.lonWidth() <= box[0];
    }
}
