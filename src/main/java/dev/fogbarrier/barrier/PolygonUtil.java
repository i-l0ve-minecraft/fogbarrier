package dev.fogbarrier.barrier;

import java.util.List;

/**
 * Pure 2D polygon helpers used by the server enforcement, the web editor and the client fog.
 */
public final class PolygonUtil {
    private static final double EPS = 1e-9;
    private static final double MAX_COORD = 30_000_000.0;

    private PolygonUtil() {
    }

    private static double cross(double ax, double az, double bx, double bz, double cx, double cz) {
        return (bx - ax) * (cz - az) - (bz - az) * (cx - ax);
    }

    /** Returns true when the point lies inside the polygon or on its boundary. */
    public static boolean contains(List<BarrierPoint> poly, double x, double z) {
        final int n = poly.size();
        if (n < 3) {
            return false;
        }
        boolean inside = false;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            final double xi = poly.get(i).x();
            final double zi = poly.get(i).z();
            final double xj = poly.get(j).x();
            final double zj = poly.get(j).z();

            if (pointSegmentDistanceSq(x, z, xj, zj, xi, zi) < 1e-14) {
                return true; // exactly on the edge
            }

            final boolean crosses = (zi > z) != (zj > z);
            if (crosses) {
                final double xAtZ = (xj - xi) * (z - zi) / (zj - zi) + xi;
                if (x < xAtZ) {
                    inside = !inside;
                }
            }
        }
        return inside;
    }

    /** Minimal distance from the point to any polygon edge. */
    public static double distanceToEdge(List<BarrierPoint> poly, double x, double z) {
        final int n = poly.size();
        if (n < 2) {
            return Double.MAX_VALUE;
        }
        double best = Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            final BarrierPoint a = poly.get(i);
            final BarrierPoint b = poly.get((i + 1) % n);
            best = Math.min(best, Math.sqrt(pointSegmentDistanceSq(x, z, a.x(), a.z(), b.x(), b.z())));
        }
        return best;
    }

    public static double area(List<BarrierPoint> poly) {
        final int n = poly.size();
        if (n < 3) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            final BarrierPoint a = poly.get(i);
            final BarrierPoint b = poly.get((i + 1) % n);
            sum += a.x() * b.z() - b.x() * a.z();
        }
        return Math.abs(sum) * 0.5;
    }

    /**
     * @return null when the polygon is valid, otherwise a human-readable error (Russian, shown in the web panel).
     */
    public static String validate(List<BarrierPoint> points, boolean enabled) {
        if (points.size() > Barrier.MAX_POINTS) {
            return "Слишком много точек: максимум " + Barrier.MAX_POINTS;
        }
        for (final BarrierPoint p : points) {
            if (!Double.isFinite(p.x()) || !Double.isFinite(p.z())) {
                return "Некорректные координаты точки";
            }
            if (Math.abs(p.x()) > MAX_COORD || Math.abs(p.z()) > MAX_COORD) {
                return "Координаты должны быть в пределах ±30 000 000";
            }
        }
        if (enabled && points.size() < 3) {
            return "Для включённой границы нужно минимум 3 точки";
        }
        if (points.size() >= 3) {
            if (!isSimple(points)) {
                return "Линии границы пересекаются или точки повторяются";
            }
            if (area(points) < 1.0) {
                return "Слишком маленькая площадь границы";
            }
        }
        return null;
    }

    public static boolean isSimple(List<BarrierPoint> poly) {
        final int n = poly.size();
        if (n < 3) {
            return true;
        }
        // Duplicate vertices (including repeating the first point at the end) are not allowed.
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                final double dx = poly.get(i).x() - poly.get(j).x();
                final double dz = poly.get(i).z() - poly.get(j).z();
                if (dx * dx + dz * dz < 1e-12) {
                    return false;
                }
            }
        }
        for (int i = 0; i < n; i++) {
            final BarrierPoint a = poly.get(i);
            final BarrierPoint b = poly.get((i + 1) % n);
            for (int j = i + 1; j < n; j++) {
                if (j == i || (j + 1) % n == i || j == (i + 1) % n) {
                    continue; // adjacent edges share a vertex
                }
                final BarrierPoint c = poly.get(j);
                final BarrierPoint d = poly.get((j + 1) % n);
                if (segmentsIntersect(a, b, c, d)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns a point inside the polygon closest to where the outside player tried to be.
     *
     * @param fallbackX last known inside X, may be null
     * @param fallbackZ last known inside Z, may be null
     */
    public static double[] clampInside(List<BarrierPoint> poly, double x, double z,
                                       Double fallbackX, Double fallbackZ, double preferredInset) {
        if (poly.size() < 3 || contains(poly, x, z)) {
            return new double[]{x, z};
        }

        final int n = poly.size();
        // First try the edge nearest to the player, then all edges.
        int nearest = 0;
        double nearestD2 = Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            final BarrierPoint a = poly.get(i);
            final BarrierPoint b = poly.get((i + 1) % n);
            final double d2 = pointSegmentDistanceSq(x, z, a.x(), a.z(), b.x(), b.z());
            if (d2 < nearestD2) {
                nearestD2 = d2;
                nearest = i;
            }
        }

        final double[] insets = {preferredInset, preferredInset * 0.5, preferredInset * 0.25, 0.05};
        for (final double inset : insets) {
            // pass 0: nearest edge, pass 1: every edge
            for (int pass = 0; pass < 2; pass++) {
                final int from = pass == 0 ? nearest : 0;
                final int to = pass == 0 ? nearest + 1 : n;
                for (int i = from; i < to; i++) {
                    final BarrierPoint a = poly.get(i);
                    final BarrierPoint b = poly.get((i + 1) % n);
                    final double ex = b.x() - a.x();
                    final double ez = b.z() - a.z();
                    final double len = Math.hypot(ex, ez);
                    if (len < EPS) {
                        continue;
                    }
                    final double[] p = closestPointOnSegment(x, z, a.x(), a.z(), b.x(), b.z());
                    final double nx = -ez / len;
                    final double nz = ex / len;
                    for (int sign = -1; sign <= 1; sign += 2) {
                        final double cx = p[0] + nx * inset * sign;
                        final double cz = p[1] + nz * inset * sign;
                        if (contains(poly, cx, cz)) {
                            return new double[]{cx, cz};
                        }
                    }
                }
                if (pass == 0) {
                    // Only the nearest edge is tried quickly first, then all edges at the same inset.
                    continue;
                }
            }
        }

        if (fallbackX != null && fallbackZ != null && contains(poly, fallbackX, fallbackZ)) {
            return new double[]{fallbackX, fallbackZ};
        }

        double cx = 0.0;
        double cz = 0.0;
        for (final BarrierPoint p : poly) {
            cx += p.x();
            cz += p.z();
        }
        cx /= n;
        cz /= n;
        if (contains(poly, cx, cz)) {
            return new double[]{cx, cz};
        }

        // Concave polygon: walk from the centroid towards the vertices and pick the first inside point.
        for (final BarrierPoint p : poly) {
            for (int step = 1; step <= 8; step++) {
                final double t = step / 9.0;
                final double px = cx + (p.x() - cx) * t;
                final double pz = cz + (p.z() - cz) * t;
                if (contains(poly, px, pz)) {
                    return new double[]{px, pz};
                }
            }
        }
        return new double[]{cx, cz};
    }

    private static double pointSegmentDistanceSq(double px, double pz, double ax, double az, double bx, double bz) {
        final double dx = bx - ax;
        final double dz = bz - az;
        final double len2 = dx * dx + dz * dz;
        double t = 0.0;
        if (len2 > EPS) {
            t = ((px - ax) * dx + (pz - az) * dz) / len2;
            t = Math.max(0.0, Math.min(1.0, t));
        }
        final double cx = ax + t * dx;
        final double cz = az + t * dz;
        final double ex = px - cx;
        final double ez = pz - cz;
        return ex * ex + ez * ez;
    }

    private static double[] closestPointOnSegment(double px, double pz, double ax, double az, double bx, double bz) {
        final double dx = bx - ax;
        final double dz = bz - az;
        final double len2 = dx * dx + dz * dz;
        double t = 0.0;
        if (len2 > EPS) {
            t = ((px - ax) * dx + (pz - az) * dz) / len2;
            t = Math.max(0.0, Math.min(1.0, t));
        }
        return new double[]{ax + t * dx, az + t * dz};
    }

    private static boolean onSegment(BarrierPoint a, BarrierPoint b, double px, double pz) {
        return px >= Math.min(a.x(), b.x()) - 1e-7 && px <= Math.max(a.x(), b.x()) + 1e-7
                && pz >= Math.min(a.z(), b.z()) - 1e-7 && pz <= Math.max(a.z(), b.z()) + 1e-7;
    }

    private static boolean segmentsIntersect(BarrierPoint a, BarrierPoint b, BarrierPoint c, BarrierPoint d) {
        final double d1 = cross(c.x(), c.z(), d.x(), d.z(), a.x(), a.z());
        final double d2 = cross(c.x(), c.z(), d.x(), d.z(), b.x(), b.z());
        final double d3 = cross(a.x(), a.z(), b.x(), b.z(), c.x(), c.z());
        final double d4 = cross(a.x(), a.z(), b.x(), b.z(), d.x(), d.z());

        if (((d1 > EPS && d2 < -EPS) || (d1 < -EPS && d2 > EPS))
                && ((d3 > EPS && d4 < -EPS) || (d3 < -EPS && d4 > EPS))) {
            return true;
        }
        if (Math.abs(d1) <= 1e-7 && onSegment(c, d, a.x(), a.z())) return true;
        if (Math.abs(d2) <= 1e-7 && onSegment(c, d, b.x(), b.z())) return true;
        if (Math.abs(d3) <= 1e-7 && onSegment(a, b, c.x(), c.z())) return true;
        return Math.abs(d4) <= 1e-7 && onSegment(a, b, d.x(), d.z());
    }
}
