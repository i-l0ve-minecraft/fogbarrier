package dev.fogbarrier.barrier;

import java.util.List;

/**
 * Barrier for a single dimension. Players are kept inside the polygon described by {@link #points()}.
 */
public record Barrier(boolean enabled, List<BarrierPoint> points) {
    public static final Barrier EMPTY = new Barrier(false, List.of());
    public static final int MAX_POINTS = 512;

    public Barrier {
        points = points == null ? List.of() : List.copyOf(points);
    }

    public boolean isActive() {
        return enabled && points.size() >= 3;
    }

    public Barrier withEnabled(boolean enabled) {
        return new Barrier(enabled, points);
    }

    public Barrier withPoints(List<BarrierPoint> points) {
        return new Barrier(enabled, points);
    }
}
